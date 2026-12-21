package core.rivers;

import core.util.Hash;
import core.util.Noise;

/**
 * The river and lake graph of one node grid (one region). Built once from a
 * {@link FlowField}; immutable afterwards and safe to read from any thread.
 *
 * Every land node has exactly one outgoing link, to its receiver. A link is a
 * RIVER EDGE (gets a carved channel) when the node's discharge is above the
 * threshold. So rivers form a forest whose roots are in the sea, tributaries
 * join at nodes, and discharge only grows downstream.
 *
 * WATER LEVELS
 * Each node has an integer still-water level (blocks above sea level). Levels
 * never increase downstream. All nodes of one lake share one level. Levels
 * are fitted UNDER the natural ground beside the river (capLevelsToTerrain),
 * so banks never have to be built up. The level only changes between the
 * nodes of an edge (steps, see {@link Edge}), never at a node, so around every
 * confluence the water is flat.
 */
public final class RiverNetwork {
    public final int w, h;
    /** Node spacing in blocks. */
    public final double cellSize;
    public final FlowField flow;
    /** Terrain elevation per node (the lake BED inside lakes), blocks relative to sea level. */
    public final float[] terrain;

    /** Half channel width at the node in blocks; 0 if the node carries no river. */
    public final float[] halfWidth;
    /**
     * The largest halfWidth of this network (river mouths widen to 1.6 times
     * that). River width has no cap (the user: rivers "without a max size";
     * until 2026-11-17 it was capped at 48 blocks), so searches for channels
     * near a point reach this far, not a fixed distance.
     */
    public final double maxHalfWidth;
    /** Channel depth at the node in blocks. */
    public final float[] depth;
    /** Integer water level per land node (0 = sea level). */
    public final int[] level;
    /** Lake index per node, -1 if the node is not part of a lake. */
    public final int[] lakeId;
    /** Integer water level per lake. */
    public final int[] lakeLevel;
    /**
     * Distance from each node to the nearest lake node, in node spacings (0 on
     * lake nodes, at most LAKE_DIST_CAP). Lake water reaches about
     * LAKE_WATER_REACH spacings from its nodes, so (bilinear distance -
     * LAKE_WATER_REACH) * cellSize approximates the distance to lake water.
     */
    public final float[] lakeNodeDist;
    public static final float LAKE_DIST_CAP = 4f;
    public static final double LAKE_WATER_REACH = 0.95;
    /**
     * Islands in lakes (see computeIslands). Lake L's islands are numbers
     * islandFirst[L] .. islandFirst[L + 1] - 1; island q's values are
     * island[q * ISL_STRIDE + ISL_...]. The rasterizer raises the lake floor
     * into them (RiverRasterizer.lakeFloor).
     */
    public final int[] islandFirst;
    public final float[] island;
    /** Centre, blocks from the grid origin. */
    public static final int ISL_X = 0, ISL_Z = 1;
    /** Mean radius of the dry part (blocks). */
    public static final int ISL_R = 2;
    /** Height of the land above the water where it is full (blocks), before relief. */
    public static final int ISL_H = 3;
    /** Underwater flank: blocks of depth per block outwards. */
    public static final int ISL_SLOPE = 4;
    /** Beyond this distance from the centre (blocks) the island changes nothing. */
    public static final int ISL_REACH = 5;
    /** Unit vector of the long axis, and the axis factor k: half lengths r * k and r / k. */
    public static final int ISL_AX = 6, ISL_AZ = 7, ISL_K = 8;
    /** How far the outline wobbles in and out (share of the radius). */
    public static final int ISL_WARP = 9;
    /** Share of the radius (from the centre) at full height: 0 = a single rise to the middle, 0.7 = a flat top. */
    public static final int ISL_PLATEAU = 10;
    /** Amplitude of the hills and dips on top (blocks). */
    public static final int ISL_RELIEF = 11;
    public static final int ISL_STRIDE = 12;
    /** Node box of each lake, 4 ints per lake: i0, j0, i1, j1 (inclusive). */
    public final int[] lakeBox;
    /** River vertex position per node, in blocks from the grid origin (corner of node 0,0). */
    public final float[] px, pz;
    /**
     * Centre line of each river edge (node a to its receiver) as a polyline
     * through a smooth curve (see shapeCurve): points curveStart[a] ..
     * curveStart[a] + curveCount[a] - 1 of curveX / curveZ (blocks from the
     * grid origin) with curveT, the share of the edge's length up to each
     * point (0 at A, 1 at B). arcLen[a] is the edge's length along the curve.
     */
    private final int[] curveStart;
    private final byte[] curveCount;
    private final float[] curveX, curveZ, curveT, arcLen;
    /** How much each edge bends (0 = straight from vertex to vertex, 1 = the full curve); follows flatness. */
    private final float[] curviness;
    /**
     * Small meanders inside each edge on flat ground (see shapeCurve): signed
     * size of the edge's sideways half-wave, as a share of WIGGLE_SHARE of its
     * length; the sign alternates edge by edge along each river.
     */
    private final float[] wiggle;
    /** The upstream neighbour with the largest discharge, or -1. Defines the "main stem". */
    public final int[] mainDonor;
    /** Strahler stream order of river nodes (1 = headwater); 0 for non-river nodes. */
    public final byte[] strahler;
    /** Discharge (in nodes) at which a river (a creek) starts, after applying cell size. */
    public final double minDischarge;
    /**
     * Discharge (in nodes) from which rivers grow wider than the narrowest
     * creek (width_coeff wide): the config's min_catchment_blocks2. Creeks
     * start at CREEK_START of it and keep the narrowest width until here.
     */
    public final double widthDischarge;
    /**
     * Creeks start at this share of the config's catchment (the user,
     * 2026-11-19: water features about twice as common outside deserts). The
     * rivers' widths and where they split stay as they were: both are
     * measured from widthDischarge. Done here, not by halving the config's
     * default, because every config file states its catchment (all defaults
     * are written out) and would have kept the old one.
     */
    public static final double CREEK_START = 0.45;
    /** Seed used for vertex jitter; the rasterizer reuses it for shoreline noise. */
    public final long seed;
    /**
     * How wet each node is: the water running off it over the land's mean (1
     * = an average place, 0 = nothing runs off); null = 1 everywhere. The
     * discharge counts that water already; the rasterizer uses this for
     * lakes in hollows.
     */
    public final float[] wetness;
    /**
     * What open water loses per node beyond the rain falling on it, in
     * discharge units (0 where rain makes up for it); null = 0 everywhere.
     * A lake whose inflow does not make up for this over its whole area stays
     * a dry hollow (labelLakes).
     */
    public final float[] evaporation;

    /*
     * Moisture big rivers bring to the land beside them (the user, 2026-11-19:
     * rivers bring a little humidity, by their size; under 10 creeks' worth
     * none, 10+ barely changes a desert, 20+ may turn it into another biome,
     * bigger more). Strength by size: log2(Q / (MOIST_MIN_RATIO creeks)) / 3,
     * so 0 at 10 creeks (widthDischarge), 0.33 at 20, 0.67 at 40, 1 from 80;
     * side channels of splits by their share of the water. Reach: MOIST_REACH
     * x strength blocks from the water's edge, so in proportion to how much
     * of the bank the river covers (MOIST_COVER x strength): 60 blocks at
     * 60 % cover, 40 at 40 %, 20 at 20 %, i.e. a block per percent. (The
     * user doubled it from 15 .. 45 to 30 .. 90, then, 2026-11-19: the reach
     * has to follow the cover, no 60 blocks for a river that only covers 40 %
     * of its bank; then the largest reach 90 -> 60.)
     *
     * Measured from the real river line at every query (moistureAt), through
     * a list of the rivers near each node cell: the first version stored the
     * value per node and read it between nodes, which drew squares.
     *
     * The edge is blobby, not a falloff (the user: far out all old humidity,
     * then more and more blobs towards the river, half and half at it): a
     * point gets the river's whole strength where the caller's noise u (0..1)
     * is below half its closeness (1 at the water, 0 at the reach), else
     * nothing; so the moist blobs cover none of the land at the reach and
     * half of it at the bank.
     */
    static final double MOIST_MIN_RATIO = 10.0, MOIST_REACH = 60.0;
    /**
     * Share of the land the moist blobs cover at the bank of the strongest
     * rivers (80+ creeks); smaller rivers cover less, in proportion to their
     * strength (20 creeks: 20 %). The user: first half, then 70 %, then up
     * to 60 % growing with the river's size.
     */
    static final double MOIST_COVER = 0.6;
    /** Moisture sources: node edge a (kind 0) or side channel piece q (kind 1), with strength, reach and half width. */
    private int[] moistId;
    private byte[] moistKind;
    private float[] moistS, moistR, moistHw;
    /** Sources near each node cell: moistList[moistStart[c] .. moistStart[c + 1] - 1]. */
    private int[] moistStart, moistList;

    private void indexMoisture() {
        int n = w * h;
        double minQ = MOIST_MIN_RATIO * widthDischarge * (p.riverWater / p.moistWater);
        java.util.ArrayList<double[]> src = new java.util.ArrayList<>();          // kind, id, strength, reach, hw, x0, z0, x1, z1
        for (int a = 0; a < n; a++) {
            if (!hasEdge(a) || lakeId[a] >= 0) continue;
            double share = splits.branchScale == null || splits.branchScale[a] <= 0 ? 1.0
                : StrictMath.pow(splits.branchScale[a], 1.0 / p.widthExp);              // the original channel's share along a split
            double q = flow.discharge[a] * share;
            if (q <= minQ) continue;
            int b = flow.receiver[a];
            src.add(new double[] {0, a, strength(q / minQ), 0, halfWidth[a],
                Math.min(px[a], px[b]), Math.min(pz[a], pz[b]), Math.max(px[a], px[b]), Math.max(pz[a], pz[b])});
        }
        for (int s = 0; s < splits.pieces; s++) {
            // Not oxbow lakes: still water beside a river that already brings
            // more than a small lake would (LAKE_MOIST), over the same ground.
            if (oxbowPiece(s)) continue;
            int a = splits.nodeA[s];
            double main =splits.branchScale == null || splits.branchScale[a] <= 0 ? 1.0 : StrictMath.pow(splits.branchScale[a], 1.0 / p.widthExp);
            double q = flow.discharge[a] * (1.0 - main);
            if (q <= minQ) continue;
            double[] pts = sidePiecePoints(s);
            double x0 = Double.MAX_VALUE, z0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, z1 = -Double.MAX_VALUE;
            for (int k = 0; k < pts.length; k += 2) {
                x0 = Math.min(x0, pts[k]); x1 = Math.max(x1, pts[k]); z0 = Math.min(z0, pts[k + 1]); z1 = Math.max(z1, pts[k + 1]);
            }
            src.add(new double[] {1, s, strength(q / minQ), 0, sideHalfWidth(s), x0, z0, x1, z1});
        }
        int m = src.size();
        moistId = new int[m];
        moistKind = new byte[m];
        moistS = new float[m];
        moistR = new float[m];
        moistHw = new float[m];
        int[] count = new int[n + 1];
        int[][] box = new int[m][];
        for (int k = 0; k < m; k++) {
            double[] v = src.get(k);
            moistKind[k] = (byte) v[0];
            moistId[k] = (int) v[1];
            moistS[k] = (float) v[2];
            moistR[k] = (float) Math.max(1.0, MOIST_REACH * v[2]);                    // >= 1 so smoothstep(0, reach) stays defined
            moistHw[k] = (float) v[4];
            double pad = moistR[k] + v[4] + cellSize;                                   // curves bend off the straight line a little
            int i0 = Math.max(0, (int) Math.floor((v[5] - pad) / cellSize)), i1 = Math.min(w - 1, (int) Math.floor((v[7] + pad) / cellSize));
            int j0 = Math.max(0, (int) Math.floor((v[6] - pad) / cellSize)), j1 = Math.min(h - 1, (int) Math.floor((v[8] + pad) / cellSize));
            box[k] = new int[] {i0, j0, i1, j1};
            for (int j = j0; j <= j1; j++) for (int i = i0; i <= i1; i++) count[j * w + i + 1]++;
        }
        for (int c = 0; c < n; c++) count[c + 1] += count[c];
        moistStart = count.clone();
        moistList = new int[count[n]];
        int[] fill = java.util.Arrays.copyOf(count, n);
        for (int k = 0; k < m; k++) {
            for (int j = box[k][1]; j <= box[k][3]; j++) for (int i = box[k][0]; i <= box[k][2]; i++) moistList[fill[j * w + i]++] = k;
        }
    }

    private static double strength(double ratio) {
        return Math.min(1.0, Math.log(ratio) / Math.log(2) / 3.0);
    }

    /**
     * River moisture (0..1) at grid-local block position (lx, lz), given the
     * caller's blob noise u (0..1, smooth over a dozen blocks or so): the
     * strongest river whose blobs cover the point. See the comment above.
     */
    public double moistureAt(double lx, double lz, double u) {
        if (moistStart == null) return 0;
        int i = (int) Math.floor(lx / cellSize), j = (int) Math.floor(lz / cellSize);
        if (i < 0 || j < 0 || i >= w || j >= h) return 0;
        int c = j * w + i;
        double best = 0;
        for (int k = moistStart[c]; k < moistStart[c + 1]; k++) {
            int s = moistList[k];
            if (moistS[s] <= best) continue;
            double d = (moistKind[s] == 0 ? centreLineDistance(moistId[s], lx, lz) : sideCentreLineDistance(moistId[s], lx, lz)) - moistHw[s];
            double close = 1.0 - Noise.smoothstep(0, moistR[s], Math.max(0, d));
            if (close <= 0) continue;
            double v = moistS[s] * Noise.smoothstep(-0.04, 0.04, MOIST_COVER * moistS[s] * close - u);
            if (v > best) best = v;
        }
        // Lakes (on rivers) moisten their shores like a river of strength
        // LAKE_MOIST, half the largest rivers' (the user, 2026-11-20: lakes
        // "give humidity as rivers do, but to a lesser degree, like half"): the
        // same blobs, reach MOIST_REACH x LAKE_MOIST blocks from the water.
        if (best < LAKE_MOIST && lakeNodeDist != null) {
            double reach = MOIST_REACH * LAKE_MOIST, d = lakeWaterDistance(lx, lz);
            if (d < reach) {
                double close = 1.0 - Noise.smoothstep(0, reach, d);
                best = Math.max(best, LAKE_MOIST * Noise.smoothstep(-0.04, 0.04, MOIST_COVER * LAKE_MOIST * close - u));
            }
        }
        return best;
    }

    /** Moisture strength of lakes, as a river's (1 = the largest rivers): see moistureAt. */
    static final double LAKE_MOIST = 0.5;

    /** Wetness at grid-local block position (lx, lz), bilinear between nodes. */
    public double wetnessAt(double lx, double lz) {
        if (wetness == null) return 1;
        double u = lx / cellSize - 0.5, v = lz / cellSize - 0.5;
        int i0 = (int) Math.floor(u), j0 = (int) Math.floor(v);
        double fx = u - i0, fz = v - j0, s = 0;
        for (int q = 0; q < 4; q++) {
            int ni = Math.max(0, Math.min(w - 1, i0 + (q & 1))), nj = Math.max(0, Math.min(h - 1, j0 + (q >> 1)));
            s += wetness[nj * w + ni] * ((q & 1) == 0 ? 1 - fx : fx) * ((q >> 1) == 0 ? 1 - fz : fz);
        }
        return s;
    }

    private final RiverParams p;

    /** Reaches where a big river splits around an island, and their side channels (see computeSplits). */
    private final Splits splits;

    /** Step schedules (see computeSchedules): for river node a, entries schedStart[a] .. + schedCount[a] - 1. */
    private final int[] schedStart;
    private final byte[] schedCount;
    private final float[] schedT;
    private final int[] schedLevel;
    /** Delta distributary courses proposed by the caller (see the constructor), or null. */
    private final double[][] proposedDistributaries;

    /**
     * @param base natural ground height at grid-local block coordinates (the
     *             smooth terrain the rasterizer starts from); water levels and
     *             steps are fitted under it, see capLevelsToTerrain.
     */
    /** Global index of grid node (0, 0) for hashing (0 unless given). */
    private final long gi0, gj0;
    /** True if gi0, gj0 were given: per-node draws (splits, oxbows, lake islands) are hashed from global indices. */
    private final boolean globalHash;

    /**
     * What per-node random draws hash for node c: its grid index, or with
     * global indices (plate worlds) a key from them, so the two regions at a
     * border draw the same side channels, oxbows and islands there (they
     * were hashed from grid indices, which differ by the region's size).
     */
    private long key(int c) {
        return globalHash ? Hash.of(0x4E4F4445L, gi0 + c % w, gj0 + c / w) : c;
    }

    public RiverNetwork(FlowField flow, float[] terrain, double cellSize, long seed, RiverParams p, BaseHeight base) {
        this(flow, terrain, cellSize, seed, p, base, null, null);
    }

    /**
     * The flow's discharge should count the water that runs off each node
     * (rain minus evaporation), so where few creeks start and how big rivers
     * grow follow how wet the land is.
     *
     * @param wetness     per node, see the field (null = 1 everywhere)
     * @param evaporation per node, see the field (null = 0 everywhere)
     */
    public RiverNetwork(FlowField flow, float[] terrain, double cellSize, long seed, RiverParams p, BaseHeight base,
                        float[] wetness, float[] evaporation) {
        this(flow, terrain, cellSize, seed, p, base, wetness, evaporation, null);
    }

    /**
     * @param distributaries courses of delta distributaries proposed by
     *        core.terrain.Deltas, {x0, z0, x1, z1} in blocks from the grid
     *        origin, from a river's mouth to a finger's tip (null = none);
     *        see computeDistributaries
     */
    public RiverNetwork(FlowField flow, float[] terrain, double cellSize, long seed, RiverParams p, BaseHeight base,
                        float[] wetness, float[] evaporation, double[][] distributaries) {
        this(flow, terrain, cellSize, seed, p, base, wetness, evaporation, distributaries, Long.MIN_VALUE, 0);
    }

    /**
     * @param gi0, gj0 global index of grid node (0, 0): the node jitter and the
     *                 meanders are hashed from global indices, so overlapping
     *                 grids (plate-world regions and their aprons) shape a
     *                 river crossing a border alike. Long.MIN_VALUE: grid indices.
     */
    public RiverNetwork(FlowField flow, float[] terrain, double cellSize, long seed, RiverParams p, BaseHeight base,
                        float[] wetness, float[] evaporation, double[][] distributaries, long gi0, long gj0) {
        this(flow, terrain, cellSize, seed, p, base, wetness, evaporation, distributaries, gi0, gj0, null);
    }

    /**
     * @param keepLakes per node (or null): a hollow holding any of these nodes is
     *                  a lake whatever its water balance (impact craters on land,
     *                  core.terrain.RegionGenerator: their own floor is all that
     *                  drains into them, and they dried out, leaving a bowl under
     *                  the sea's level that took ocean biomes inland).
     */
    public RiverNetwork(FlowField flow, float[] terrain, double cellSize, long seed, RiverParams p, BaseHeight base,
                        float[] wetness, float[] evaporation, double[][] distributaries, long gi0, long gj0, boolean[] keepLakes) {
        this.keepLakes = keepLakes;
        this.gi0 = gi0 == Long.MIN_VALUE ? 0 : gi0;
        this.gj0 = gi0 == Long.MIN_VALUE ? 0 : gj0;
        this.globalHash = gi0 != Long.MIN_VALUE;
        if (flow.discharge == null) throw new IllegalArgumentException("call FlowRouter.accumulate first");
        this.proposedDistributaries = distributaries;
        this.wetness = wetness;
        this.evaporation = evaporation;
        this.flow = flow;
        this.terrain = terrain;
        this.w = flow.w;
        this.h = flow.h;
        this.cellSize = cellSize;
        this.seed = seed;
        this.p = p;
        int n = w * h;
        this.halfWidth = new float[n];
        this.depth = new float[n];
        this.level = new int[n];
        this.lakeId = new int[n];
        this.px = new float[n];
        this.pz = new float[n];
        this.mainDonor = new int[n];
        this.strahler = new byte[n];
        this.widthDischarge = Math.max(p.minCatchmentCells, p.minCatchmentBlocks2 / (cellSize * cellSize));
        this.minDischarge = Math.max(p.minCatchmentCells, CREEK_START * p.minCatchmentBlocks2 / (cellSize * cellSize));

        float[] waterZ = flow.filled.clone();
        this.lakeLevel = labelLakes(waterZ);
        this.lakeNodeDist = lakeDistances();
        for (int c : flow.order) level[c] = (int) Math.floor(waterZ[c]);
        computeWidths();
        float widest = 0;
        for (float v : halfWidth) widest = Math.max(widest, v);
        this.maxHalfWidth = widest;
        computeMainDonors();
        this.curviness = new float[n];
        this.wiggle = new float[n];
        computePositions(seed);
        // Curved centre lines (polylines) of every river edge.
        this.curveStart = new int[n];
        this.curveCount = new byte[n];
        int points = 0;
        for (int a = 0; a < n; a++) {
            if (!hasEdge(a)) continue;
            int b = flow.receiver[a];
            double chord = Math.hypot(px[b] - px[a], pz[b] - pz[a]);
            int segs = Math.max(2, Math.min(12, (int) Math.ceil(chord / CURVE_STEP)));
            curveStart[a] = points;
            curveCount[a] = (byte) (segs + 1);
            points += segs + 1;
        }
        this.curveX = new float[points];
        this.curveZ = new float[points];
        this.curveT = new float[points];
        this.arcLen = new float[n];
        for (int a = 0; a < n; a++) if (hasEdge(a)) shapeCurve(a, curviness[a]);
        // Natural banks along every river edge, used twice below.
        double[][] prof = new double[n][];
        double[] lenOf = new double[n];
        for (int a = 0; a < n; a++) {
            int b = flow.receiver[a];
            if (halfWidth[a] <= 0 || b < 0) continue;
            lenOf[a] = Math.max(1e-6, arcLen[a]);
            prof[a] = bankProfile(a, b, lenOf[a], base);
        }
        capLevelsToTerrain(prof, lenOf);
        drownShortTributaries();
        computeStrahler();
        lowerRidgeMouths(lenOf, base);
        if (p.gentleSteps) spreadDrops(lenOf, prof);
        stepsOutOfBends();
        drownShortTributaries();                                // again: tributaries of nodes stepsOutOfBends lowered
        // A fall to the sea's level on an edge too short to bring it SEA_FALL_BACK
        // blocks back (computeSchedules: never before the edge's first step
        // place) moves to the edge before it: the edge's upper node takes the
        // sea's level, so the edges arriving there fall (the user, 2026-12-10,
        // seed 0 at -4229 -6582: falls into the sea "still need to be brought
        // back a little, like, 5 blocks at least"). Not a lake's node; once
        // (the edges arriving there are not looked at again).
        java.util.List<Integer> toSea = new java.util.ArrayList<>();
        for (int a = 0; a < n; a++) {
            int b = flow.receiver[a];
            if (prof[a] == null || b < 0 || lakeId[a] >= 0) continue;
            boolean ocean = flow.isOcean(b);
            int lb = ocean ? 0 : Math.min(level[b], level[a]);
            if (lb != 0 || level[a] - lb < (ocean ? PLUNGE_MIN : FALL_MIN)) continue;
            double len = lenOf[a], t0 = zoneStart(a, len), t1 = ocean ? Math.max(zoneEnd(a, b, len), PLUNGE_END) : zoneEnd(a, b, len);
            if ((t1 - t0) * len < SEA_FALL_BACK) toSea.add(a);
        }
        for (int a : toSea) level[a] = 0;
        // Wider banks of the edges that drop to the sea's level onto land (see
        // SEA_FALL_REACH), after the caps, which settle those levels.
        double[][] wide = new double[n][];
        for (int a = 0; a < n; a++) {
            int b = flow.receiver[a];
            if (prof[a] == null || flow.isOcean(b) || level[b] > 0 || level[a] - level[b] < FALL_MIN) continue;
            wide[a] = bankProfile(a, b, lenOf[a], base, SEA_FALL_REACH);
        }
        // Inland falls: the ground further out either side too (FALL_SIDE_REACH),
        // see computeSchedules.
        double[][] side = new double[n][];
        for (int a = 0; a < n; a++) {
            int b = flow.receiver[a];
            if (prof[a] == null || b < 0) continue;
            int lb = flow.isOcean(b) ? 0 : Math.min(level[b], level[a]);
            if (level[a] - lb < (flow.isOcean(b) ? PLUNGE_MIN : FALL_MIN)) continue;
            side[a] = bankProfile(a, b, lenOf[a], base, FALL_SIDE_REACH);
        }
        Object[] sched = computeSchedules(prof, lenOf, wide, side);
        this.schedStart = (int[]) sched[0];
        this.schedCount = (byte[]) sched[1];
        this.schedT = (float[]) sched[2];
        this.schedLevel = (int[]) sched[3];
        straightenWhereStepsCross();
        this.splits = computeSplits(base);
        int lakes = lakeLevel.length;
        this.lakeBox = new int[4 * lakes];
        for (int k = 0; k < lakes; k++) { lakeBox[4 * k] = w; lakeBox[4 * k + 1] = h; lakeBox[4 * k + 2] = -1; lakeBox[4 * k + 3] = -1; }
        for (int c = 0; c < n; c++) {
            int k = lakeId[c];
            if (k < 0) continue;
            int i = c % w, j = c / w;
            lakeBox[4 * k] = Math.min(lakeBox[4 * k], i);
            lakeBox[4 * k + 1] = Math.min(lakeBox[4 * k + 1], j);
            lakeBox[4 * k + 2] = Math.max(lakeBox[4 * k + 2], i);
            lakeBox[4 * k + 3] = Math.max(lakeBox[4 * k + 3], j);
        }
        this.islandFirst = new int[lakes + 1];
        this.island = computeIslands(islandFirst, base);
        indexMoisture();
    }

    // ---------------------------------------------------------------------
    // Lakes
    // ---------------------------------------------------------------------

    /**
     * A lake is a connected set of nodes whose depression fill is deeper than
     * lakeMinDepth. Its surface elevation is the filled level of the node it
     * spills into (its "spill node"), so the lake and the start of its outflow
     * river are at the same level. Writes the lake elevation into waterZ for
     * all member nodes and returns the integer level per lake.
     */
    /** Nodes whose hollow is always a lake (null: none); see the constructor. */
    private final boolean[] keepLakes;

    private int[] labelLakes(float[] waterZ) {
        int n = w * h;
        java.util.Arrays.fill(lakeId, -1);
        int[] stack = new int[n], members = new int[n];
        int[] levels = new int[16];
        int lakes = 0;
        // Scan in flow order so that lake numbering is deterministic and each
        // lake is first reached at its outlet node (lowest filled value).
        for (int c0 : flow.order) {
            if (lakeId[c0] != -1 || !isLakeNode(c0)) continue;
            int spill = flow.receiver[c0];
            float z = spill >= 0 ? flow.filled[spill] : flow.filled[c0];
            int sp = 0, count = 0;
            stack[sp++] = c0;
            lakeId[c0] = lakes;
            while (sp > 0) {
                int c = stack[--sp];
                members[count++] = c;
                waterZ[c] = z;
                int ci = c % w, cj = c / w;
                for (int k = 0; k < 8; k++) {
                    int ni = ci + FlowRouter.DX[k], nj = cj + FlowRouter.DZ[k];
                    if (ni < 0 || nj < 0 || ni >= w || nj >= h) continue;
                    int nb = nj * w + ni;
                    if (lakeId[nb] == -1 && isLakeNode(nb)) {
                        lakeId[nb] = lakes;
                        stack[sp++] = nb;
                    }
                }
            }
            // Water balance: a hollow whose inflow (the discharge at its outlet)
            // does not make up for what the full lake would lose to evaporation
            // stays dry (-2 = seen, not a lake). Not where a river flows in: a
            // creek's worth or more keeps the lake (and the river through it).
            // The largest flow through any of its nodes (not c0's alone: a hollow can
            // join several depressions, and one with a creek in it must not dry,
            // or the creek is left standing above the ground on built-up banks).
            float inflow = flow.discharge[c0];
            for (int q = 0; q < count; q++) inflow = Math.max(inflow, flow.discharge[members[q]]);
            inflow /= (float) p.riverWater;                              // the lakes keep what they were (RiverParams.riverWater)
            boolean kept = false;
            if (keepLakes != null) for (int q = 0; q < count && !kept; q++) kept = keepLakes[members[q]];
            if (!kept && evaporation != null && inflow < minDischarge && inflow < count * evaporation[c0]) {
                for (int q = 0; q < count; q++) {
                    lakeId[members[q]] = -2;
                    waterZ[members[q]] = flow.filled[members[q]];
                }
                continue;
            }
            if (lakes == levels.length) levels = java.util.Arrays.copyOf(levels, lakes * 2);
            levels[lakes++] = (int) Math.floor(z);
        }
        for (int c = 0; c < n; c++) if (lakeId[c] == -2) lakeId[c] = -1;
        return java.util.Arrays.copyOf(levels, lakes);
    }

    /** Two-pass chamfer distance (1 / 1.414 per step) from every node to the nearest lake node. */
    private float[] lakeDistances() {
        int n = w * h;
        float[] d = new float[n];
        for (int c = 0; c < n; c++) d[c] = lakeId[c] >= 0 ? 0f : LAKE_DIST_CAP;
        final float diag = 1.41421356f;
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int c = j * w + i;
                float v = d[c];
                if (i > 0) v = Math.min(v, d[c - 1] + 1f);
                if (j > 0) {
                    v = Math.min(v, d[c - w] + 1f);
                    if (i > 0) v = Math.min(v, d[c - w - 1] + diag);
                    if (i < w - 1) v = Math.min(v, d[c - w + 1] + diag);
                }
                d[c] = v;
            }
        }
        for (int j = h - 1; j >= 0; j--) {
            for (int i = w - 1; i >= 0; i--) {
                int c = j * w + i;
                float v = d[c];
                if (i < w - 1) v = Math.min(v, d[c + 1] + 1f);
                if (j < h - 1) {
                    v = Math.min(v, d[c + w] + 1f);
                    if (i < w - 1) v = Math.min(v, d[c + w + 1] + diag);
                    if (i > 0) v = Math.min(v, d[c + w - 1] + diag);
                }
                d[c] = v;
            }
        }
        return d;
    }

    /** Approximate distance in blocks from grid-local block point (lx, lz) to node-lake water (0 inside). */
    public double lakeWaterDistance(double lx, double lz) {
        double u = lx / cellSize - 0.5, v = lz / cellSize - 0.5;
        int i0 = (int) Math.floor(u), j0 = (int) Math.floor(v);
        double fx = u - i0, fz = v - j0, s = 0;
        for (int q = 0; q < 4; q++) {
            int ni = Math.max(0, Math.min(w - 1, i0 + (q & 1))), nj = Math.max(0, Math.min(h - 1, j0 + (q >> 1)));
            s += lakeNodeDist[nj * w + ni] * ((q & 1) == 0 ? 1 - fx : fx) * ((q >> 1) == 0 ? 1 - fz : fz);
        }
        return Math.max(0, s - LAKE_WATER_REACH) * cellSize;
    }

    /** Whether lake id is an impact crater's (holds a keepLakes node). */
    public boolean isCraterLake(int lake) {
        if (keepLakes == null || lake < 0) return false;
        if (craterLake == null) {
            boolean[] cl = new boolean[lakeLevel.length];
            for (int c = 0; c < lakeId.length; c++) if (lakeId[c] >= 0 && keepLakes[c]) cl[lakeId[c]] = true;
            craterLake = cl;
        }
        return lake < craterLake.length && craterLake[lake];
    }
    private volatile boolean[] craterLake;

    private boolean isLakeNode(int c) {
        return !flow.isOcean(c) && flow.filled[c] - terrain[c] > p.lakeMinDepth;
    }

    /**
     * How many islands a lake gets: k with chance 2^-(k+1), so half of all
     * lakes none, a quarter one, an eighth two, and so on; at most ISLAND_MAX.
     * Fewer where the lake has no room for more (LakeDiag measures the result).
     */
    static final int ISLAND_MAX = 6;
    /**
     * Mean radius of an island's dry part at xz scale 1 (blocks; times node
     * spacing / 16 at other scales), drawn between these, smaller ones more
     * likely (u^1.3, mean about 14), cut down to the room the lake has.
     */
    static final double ISLAND_DRY_MIN = 4.0, ISLAND_DRY_MAX = 28.0;
    /** A lake with less room than drawn still gets an islet this large (blocks at scale 1), or none. */
    static final double ISLAND_DRY_LEAST = 2.5;
    /** Open water kept between an island and the shore, a river channel or another island (blocks). */
    static final double ISLAND_GAP = 4.0;
    /** Underwater flank: blocks of depth per block outwards, drawn between these (gentle, like the lake shores). */
    static final double ISLAND_FLANK_MIN = 0.2, ISLAND_FLANK_MAX = 0.4;
    /** Outline extent assumed when testing whether a lake has room at all (long axis times wobble). */
    static final double ISLAND_NOMINAL_EXTENT = 1.4;

    /**
     * Places the islands of every lake; fills first (per lake, see
     * islandFirst) and returns the island values (see ISL_STRIDE). Each lake
     * draws its number k (see ISLAND_MAX). Then island by island: its shape is
     * drawn first (long axis 1-1.8 times the short one in a random direction,
     * outline wobble 0.2-0.5), because that decides how far it reaches; then
     * it goes to the lake node with the most room (hash-shuffled a little, the
     * centre shifted off the node): room = distance to the lake's edge, to
     * every river channel and to the islands placed before, minus ISLAND_GAP of
     * open water. The drawn size is cut down to that room; with less room than
     * ISLAND_DRY_LEAST no more islands are placed. Islands keep clear of
     * channels because a river crossing the lake runs in a carved channel
     * that would cut through them.
     *
     * Heights come in three kinds, so islands do not all look alike: 40 % low
     * and flat (0.7-1.5 blocks above the water, small bumps), 40 % rolling
     * (1.2 blocks plus 0.06-0.14 per block of radius, hills and dips of a
     * quarter to 0.6 of that), 20 % hilly (1.5 plus 0.15-0.35 per block of
     * radius, rising to the middle, strong relief). Before, every island was
     * a dome 1.5-6 blocks high, so small ones were round, tall mounds.
     * Islands are mounds on the lake floor: the shore and level never change.
     */
    private float[] computeIslands(int[] first, BaseHeight base) {
        int lakes = lakeLevel.length, n = w * h;
        if (lakes == 0) return new float[0];
        // Distance from each lake node to the nearest node outside it (two-pass
        // chamfer, 1 / 1.414 per step; outside the grid counts as outside).
        float[] in = new float[n];
        final float diag = 1.41421356f;
        for (int c = 0; c < n; c++) in[c] = lakeId[c] >= 0 ? 1e6f : 0f;
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int c = j * w + i;
                if (in[c] == 0f) continue;
                float v = in[c];
                v = Math.min(v, (i > 0 ? in[c - 1] : 0f) + 1f);
                v = Math.min(v, (j > 0 ? in[c - w] : 0f) + 1f);
                v = Math.min(v, (i > 0 && j > 0 ? in[c - w - 1] : 0f) + diag);
                v = Math.min(v, (i < w - 1 && j > 0 ? in[c - w + 1] : 0f) + diag);
                in[c] = v;
            }
        }
        for (int j = h - 1; j >= 0; j--) {
            for (int i = w - 1; i >= 0; i--) {
                int c = j * w + i;
                if (in[c] == 0f) continue;
                float v = in[c];
                v = Math.min(v, (i < w - 1 ? in[c + 1] : 0f) + 1f);
                v = Math.min(v, (j < h - 1 ? in[c + w] : 0f) + 1f);
                v = Math.min(v, (i < w - 1 && j < h - 1 ? in[c + w + 1] : 0f) + diag);
                v = Math.min(v, (i > 0 && j < h - 1 ? in[c + w - 1] : 0f) + diag);
                in[c] = v;
            }
        }
        long salt = seed ^ 0x49534C45L;
        double scale = cellSize / 16.0;
        // Nodes of each lake, for the search.
        int[] count = new int[lakes];
        for (int c = 0; c < n; c++) if (lakeId[c] >= 0) count[lakeId[c]]++;
        int[][] nodes = new int[lakes][];
        for (int k = 0; k < lakes; k++) nodes[k] = new int[count[k]];
        java.util.Arrays.fill(count, 0);
        for (int c = 0; c < n; c++) if (lakeId[c] >= 0) nodes[lakeId[c]][count[lakeId[c]]++] = c;
        // What each lake's draws hash: its number, or with global indices the smallest key of its nodes (see key).
        long[] lakeKey = new long[lakes];
        for (int k = 0; k < lakes; k++) {
            lakeKey[k] = globalHash ? Long.MAX_VALUE : k;
            if (globalHash) for (int c : nodes[k]) lakeKey[k] = Math.min(lakeKey[k], key(c));
        }

        // Candidate centres (node centre plus a hashed shift) and their room
        // before any island is placed: distance to the lake's shore (from the
        // lake's water as the smooth ground gives it, see ShoreGrid) and to the
        // nearest river channel. (A guess from the node grid alone was too
        // rough at larger xz scales: there islands reached the shore.)
        double[][] cxs = new double[lakes][], czs = new double[lakes][], rooms = new double[lakes][];
        int roomy = 0, craters = 0;
        boolean[] hasRoom = new boolean[lakes];
        for (int lake = 0; lake < lakes; lake++) {
            int[] ns = nodes[lake];
            cxs[lake] = new double[ns.length];
            czs[lake] = new double[ns.length];
            rooms[lake] = new double[ns.length];
            // Crater lakes (keepLakes) get none: their only island is the crater's own central
            // peak where it stands over the water (the user, 2026-12-05: "dont add those islands
            // to lakes which are crater lakes, those should only perhaps have the middle island
            // from the meteor"). Nor do they count among the lakes half of which get one.
            boolean crater = false;
            if (keepLakes != null) for (int c : ns) if (keepLakes[c]) { crater = true; break; }
            if (crater) { craters++; java.util.Arrays.fill(rooms[lake], -1); continue; }
            ShoreGrid shore = null;
            for (int q = 0; q < ns.length; q++) {
                int c = ns[q];
                cxs[lake][q] = islandCentre(c % w, c, salt, 3);
                czs[lake][q] = islandCentre(c / w, c, salt, 4);
                if (in[c] < 1.0) { rooms[lake][q] = -1; continue; }           // on the lake's edge
                if (shore == null) shore = new ShoreGrid(lake, base);
                rooms[lake][q] = Math.min(shore.at(cxs[lake][q], czs[lake][q]), channelDistance(cxs[lake][q], czs[lake][q]));
                if ((rooms[lake][q] - ISLAND_GAP) / ISLAND_NOMINAL_EXTENT >= ISLAND_DRY_LEAST * scale) hasRoom[lake] = true;
            }
            if (hasRoom[lake]) roomy++;
        }
        // Lakes too narrow for any island get none, so the lakes with room get
        // their first island more often: overall, half of all lakes have one
        // (if at least half have room). Given one, each further island with
        // chance 1/2: a quarter of all lakes one, an eighth two ...
        double pFirst = Math.min(1.0, 0.5 * (lakes - craters) / Math.max(1, roomy));

        java.util.ArrayList<double[]> out = new java.util.ArrayList<>();   // ISL_STRIDE values, plus the outline extent factor
        for (int lake = 0; lake < lakes; lake++) {
            first[lake] = out.size();
            int k = 0;
            if (hasRoom[lake] && Hash.unit(Hash.of(salt, lakeKey[lake], 1)) < pFirst) {
                double u = Hash.unit(Hash.of(salt, lakeKey[lake], 2));
                k = 1;
                while (k < ISLAND_MAX && u < Math.pow(0.5, k)) k++;
            }
            // Deepest natural water of the lake, for how far an island's flank can reach.
            double deepest = 0;
            for (int c : nodes[lake]) deepest = Math.max(deepest, lakeLevel[lake] - terrain[c]);
            int placedFrom = out.size();
            for (int t = 0; t < k; t++) {
                // Shape first: it decides how far the island reaches for its radius.
                double axisK = Math.sqrt(1.0 + 0.8 * Hash.unit(Hash.of(salt, lakeKey[lake], 40 + t)));
                double angle = 2.0 * Math.PI * Hash.unit(Hash.of(salt, lakeKey[lake], 41 + t));
                double warp = 0.15 + 0.3 * Hash.unit(Hash.of(salt, lakeKey[lake], 42 + t));
                double extent = axisK * (1.0 + 0.7 * warp);                   // farthest outline point / radius (2-octave noise stays within about 0.7)
                double bestScore = 0, bx = 0, bz = 0, bRoom = 0;
                for (int q = 0; q < nodes[lake].length; q++) {
                    double room = rooms[lake][q];
                    if (room < 0) continue;                                   // on the lake's edge
                    double cx = cxs[lake][q], cz = czs[lake][q];
                    for (int o = placedFrom; o < out.size(); o++) {
                        double[] is = out.get(o);
                        room = Math.min(room, Math.hypot(cx - is[ISL_X], cz - is[ISL_Z]) - is[ISL_R] * is[ISL_STRIDE]);
                    }
                    room = (room - ISLAND_GAP) / extent;
                    if (room < ISLAND_DRY_LEAST * scale) continue;
                    double score = room * (0.7 + 0.3 * Hash.unit(Hash.of(salt, key(nodes[lake][q]), 3 + 7 * t)));
                    if (score > bestScore) { bestScore = score; bx = cx; bz = cz; bRoom = room; }
                }
                if (bestScore == 0) break;                                    // no room left
                double draw = Math.pow(Hash.unit(Hash.of(salt, lakeKey[lake], 10 + t)), 1.3);
                double r = Math.min(bRoom, scale * (ISLAND_DRY_MIN + (ISLAND_DRY_MAX - ISLAND_DRY_MIN) * draw));
                double rs = r / scale;                                        // radius as at scale 1
                double kind = Hash.unit(Hash.of(salt, lakeKey[lake], 20 + t));
                double u1 = Hash.unit(Hash.of(salt, lakeKey[lake], 21 + t)), u2 = Hash.unit(Hash.of(salt, lakeKey[lake], 22 + t)), u3 = Hash.unit(Hash.of(salt, lakeKey[lake], 23 + t));
                double hgt, plateau, relief;
                double vs = Math.sqrt(Math.max(1.0, p.yScale));               // taller worlds, somewhat hillier islands
                if (kind < 0.4) {                                             // low and flat
                    hgt = 0.7 + 0.8 * u1;
                    plateau = 0.45 + 0.3 * u2;
                    relief = 0.3 + 0.4 * u3;
                } else if (kind < 0.8) {                                      // rolling
                    hgt = (1.2 + rs * (0.06 + 0.08 * u1)) * vs;
                    plateau = 0.15 + 0.3 * u2;
                    relief = hgt * (0.25 + 0.35 * u3);
                } else {                                                      // hilly
                    hgt = (1.5 + rs * (0.15 + 0.2 * u1)) * vs;
                    plateau = 0.15 * u2;
                    relief = hgt * (0.35 + 0.35 * u3);
                }
                double slope = ISLAND_FLANK_MIN + (ISLAND_FLANK_MAX - ISLAND_FLANK_MIN) * Hash.unit(Hash.of(salt, lakeKey[lake], 30 + t));
                // Floors go down to about twice the natural depth plus the dug extra (see lakeFloor).
                double reach = r * extent + (2.0 * (deepest + p.lakeExtraDepth) + 2) / slope;
                double[] v = new double[ISL_STRIDE + 1];
                v[ISL_X] = bx; v[ISL_Z] = bz; v[ISL_R] = r; v[ISL_H] = hgt; v[ISL_SLOPE] = slope; v[ISL_REACH] = reach;
                v[ISL_AX] = Math.cos(angle); v[ISL_AZ] = Math.sin(angle); v[ISL_K] = axisK; v[ISL_WARP] = warp;
                v[ISL_PLATEAU] = plateau; v[ISL_RELIEF] = relief;
                v[ISL_STRIDE] = extent;
                out.add(v);
            }
        }
        first[lakes] = out.size();
        float[] island = new float[out.size() * ISL_STRIDE];
        for (int q = 0; q < out.size(); q++) {
            for (int f = 0; f < ISL_STRIDE; f++) island[q * ISL_STRIDE + f] = (float) out.get(q)[f];
        }
        return island;
    }

    /**
     * For island placement: distance (blocks) from the shore of one lake, on a
     * grid of a quarter node spacing over the lake's box. Water = smooth
     * ground (base) at least half a block below the lake level AND well inside
     * the lake's nodes (bilinear weight above 0.3; nearer the edge of its node
     * set the rasterizer's rim closes the lake). So about the water the
     * rasterizer makes, a little less: with ISLAND_GAP, islands keep clear.
     */
    private final class ShoreGrid {
        final double x0, z0, res;
        final int gw, gh;
        final float[] d;

        ShoreGrid(int lake, BaseHeight base) {
            int i0 = lakeBox[4 * lake], j0 = lakeBox[4 * lake + 1], i1 = lakeBox[4 * lake + 2], j1 = lakeBox[4 * lake + 3];
            res = cellSize / 4.0;
            x0 = (i0 - 1) * cellSize;
            z0 = (j0 - 1) * cellSize;
            gw = 4 * (i1 - i0 + 3) + 1;
            gh = 4 * (j1 - j0 + 3) + 1;
            int big = 1 << 28;
            int[] v = new int[gw * gh];
            for (int j = 0; j < gh; j++) {
                for (int i = 0; i < gw; i++) {
                    double lx = x0 + i * res, lz = z0 + j * res;
                    boolean wet = weight(lake, lx, lz) > 0.3 && base.at(lx, lz) < lakeLevel[lake] - 0.5;
                    v[j * gw + i] = wet ? big : 0;
                }
            }
            // Two-pass 3-4 chamfer from the dry points.
            for (int j = 0; j < gh; j++) {
                for (int i = 0; i < gw; i++) {
                    int c = j * gw + i, x = v[c];
                    if (x == 0) continue;
                    if (i > 0) x = Math.min(x, v[c - 1] + 3);
                    if (j > 0) {
                        x = Math.min(x, v[c - gw] + 3);
                        if (i > 0) x = Math.min(x, v[c - gw - 1] + 4);
                        if (i < gw - 1) x = Math.min(x, v[c - gw + 1] + 4);
                    }
                    v[c] = x;
                }
            }
            d = new float[gw * gh];
            for (int j = gh - 1; j >= 0; j--) {
                for (int i = gw - 1; i >= 0; i--) {
                    int c = j * gw + i, x = v[c];
                    if (x != 0) {
                        if (i < gw - 1) x = Math.min(x, v[c + 1] + 3);
                        if (j < gh - 1) {
                            x = Math.min(x, v[c + gw] + 3);
                            if (i < gw - 1) x = Math.min(x, v[c + gw + 1] + 4);
                            if (i > 0) x = Math.min(x, v[c + gw - 1] + 4);
                        }
                        v[c] = x;
                    }
                    d[c] = (float) (x * res / 3.0);
                }
            }
        }

        /** Distance (blocks) from grid-local (lx, lz) to the shore; 0 outside the box. */
        double at(double lx, double lz) {
            double u = (lx - x0) / res, w2 = (lz - z0) / res;
            int i = (int) Math.floor(u), j = (int) Math.floor(w2);
            if (i < 0 || j < 0 || i >= gw - 1 || j >= gh - 1) return 0;
            double fx = u - i, fz = w2 - j;
            int c = j * gw + i;
            return (d[c] * (1 - fx) + d[c + 1] * fx) * (1 - fz) + (d[c + gw] * (1 - fx) + d[c + gw + 1] * fx) * fz;
        }
    }

    /** Bilinear weight of lake L's nodes at grid-local (lx, lz): 1 deep inside its node set, 0 outside. */
    private double weight(int lake, double lx, double lz) {
        double u = lx / cellSize - 0.5, v = lz / cellSize - 0.5;
        int i0 = (int) Math.floor(u), j0 = (int) Math.floor(v);
        double fx = u - i0, fz = v - j0, m = 0;
        for (int q = 0; q < 4; q++) {
            int ni = i0 + (q & 1), nj = j0 + (q >> 1);
            if (ni < 0 || nj < 0 || ni >= w || nj >= h || lakeId[nj * w + ni] != lake) continue;
            m += ((q & 1) == 0 ? 1 - fx : fx) * ((q >> 1) == 0 ? 1 - fz : fz);
        }
        return m;
    }

    /** Island centre coordinate (blocks) for node index i along one axis: the node centre plus up to 0.3 spacings of hashed offset. */
    private double islandCentre(int i, int c, long salt, int axis) {
        return (i + 0.5 + 0.3 * Hash.signed(Hash.of(salt, key(c), axis))) * cellSize;
    }

    /**
     * Distance (blocks) from (x, z) to the edge of the nearest river channel
     * (channels counted 1.6 half widths wide, the widest a mouth gets); at
     * most 4 node spacings (looks no further).
     */
    private double channelDistance(double x, double z) {
        double room = 4.0 * cellSize;
        int reach = (int) Math.ceil((room + 1.6 * maxHalfWidth) / cellSize) + 2;
        int ci = (int) Math.floor(x / cellSize), cj = (int) Math.floor(z / cellSize);
        for (int j = Math.max(0, cj - reach); j <= Math.min(h - 1, cj + reach); j++) {
            for (int i = Math.max(0, ci - reach); i <= Math.min(w - 1, ci + reach); i++) {
                int a = j * w + i;
                if (!hasEdge(a)) continue;
                int b = flow.receiver[a];
                double d = centreLineDistance(a, x, z) - 1.6 * Math.max(halfWidth[a], halfWidth[b]);
                room = Math.min(room, d);
            }
        }
        return room;
    }

    // ---------------------------------------------------------------------
    // Width, depth
    // ---------------------------------------------------------------------

    private void computeWidths() {
        for (int c : flow.order) {
            double q = flow.discharge[c];
            if (q < minDischarge) continue;    // where little runs off (dry land), only rivers from wetter land
            // The narrowest width up to widthDischarge, then the width law; no upper cap.
            double width = p.widthCoeff * (1.0 + p.widthGrowth * (StrictMath.pow(Math.max(1.0, q / widthDischarge), p.widthExp) - 1.0));
            halfWidth[c] = (float) (0.5 * width);
            depth[c] = (float) depthForWidth(width);
        }
    }

    /**
     * How steep the river is along edge a (drop: its own drop in water level),
     * blocks per block: half its own drop per block of its length (steps and
     * falls run fast), half the drop over SLOPE_REACH edges up and down the
     * river from it, of the water or of the ground, whichever is more (water
     * levels drop in whole blocks, every few edges on flat land; the ground
     * says how steep the valley is in between).
     */
    double slopeOf(int a, int drop) {
        int top = a;
        double len = arcLen[a];
        for (int k = 0; k < SLOPE_REACH; k++) {
            int d = mainDonor[top];
            if (d < 0 || halfWidth[d] <= 0 || lakeId[d] >= 0) break;
            len += arcLen[d];
            top = d;
        }
        int bot = flow.receiver[a];
        for (int k = 0; k < SLOPE_REACH; k++) {
            if (bot < 0 || flow.isOcean(bot) || lakeId[bot] >= 0 || halfWidth[bot] <= 0) break;
            int r = flow.receiver[bot];
            if (r < 0) break;
            len += arcLen[bot];
            bot = r;
        }
        boolean sea = bot < 0 || flow.isOcean(bot);
        double water = level[top] - (sea ? 0 : level[bot]);
        double ground = terrain[top] - (bot < 0 ? 0 : sea ? Math.min(0, terrain[bot]) : terrain[bot]);
        double reach = Math.max(0, Math.max(water, ground)) / Math.max(1.0, len);
        return 0.5 * Math.max(0, drop) / Math.max(1.0, arcLen[a]) + 0.5 * reach;
    }

    /** Edge.speed of the edge leaving node a (hasEdge(a)), without building it: for Edge.speedA/B. */
    double nodeSpeed(int a) {
        int b = flow.receiver[a];
        boolean bOcean = flow.isOcean(b);
        int la = level[a], lb = bOcean ? 0 : Math.min(level[b], la);
        double d = Math.max(0.5, 0.5 * (depth[a] + depthForWidth(2 * endWidth(a, b))));
        return Math.min(1.0, Math.sqrt(Math.max(0, slopeOf(a, la - lb)) / SPEED_FULL) * Math.pow(d / SPEED_DEPTH, 2.0 / 3.0));
    }

    double depthForWidth(double width) {
        return Math.max(1.5, Math.min(p.maxDepth, p.depthBase + p.depthPerWidth * width));
    }

    private void computeMainDonors() {
        java.util.Arrays.fill(mainDonor, -1);
        for (int c : flow.order) {
            int r = flow.receiver[c];
            if (r < 0 || flow.isOcean(r)) continue;
            int m = mainDonor[r];
            if (m < 0 || flow.discharge[c] > flow.discharge[m] || (flow.discharge[c] == flow.discharge[m] && c < m)) {
                mainDonor[r] = c;
            }
        }
    }

    // ---------------------------------------------------------------------
    // Centre-line geometry
    // ---------------------------------------------------------------------

    /**
     * Node centres on a square grid would give rivers that only run in 8
     * directions. Each vertex is moved by a small hashed offset, each river is
     * smoothed along its main stem, and on flat ground a smooth meander field
     * bends it (added after the smoothing, so the bends keep their size). The
     * edges between vertices are then curves, not straight lines (shapeCurve).
     * A tributary ends at the (single) position of the node it joins, so
     * confluences stay connected whatever we do here.
     *
     * Before the curves, flat reaches had MORE random jitter (0.45 spacings)
     * and hardly any smoothing, to wind more; between straight edges that made
     * zig-zags: straight runs and sharp corners (36 % of turns at flat river
     * vertices sharper than 45 degrees). Now the jitter shrinks on flat
     * ground and is smoothed away; the winding comes from meanders and curves.
     */
    private void computePositions(long seed) {
        int n = w * h;
        // Flatness per node, 1 where the river drops less than 0.4 % towards its
        // receiver, 0 above 3 %.
        float[] flat = new float[n];
        for (int c = 0; c < n; c++) {
            int r = flow.receiver[c];
            if (flow.isOcean(c) || r < 0) continue;
            double drop = (flow.filled[c] - flow.filled[r]) / cellSize;
            double t = (drop - 0.004) / (0.03 - 0.004);
            t = t < 0 ? 0 : (t > 1 ? 1 : t);
            flat[c] = (float) (1.0 - t * t * (3 - 2 * t));
        }
        // Meander field: a SMOOTH displacement (simplex noise, MEANDER_WAVELENGTH
        // nodes across) on flat ground. Unlike the per-node jitter it moves
        // neighbouring vertices together, so it bends rivers into wider curves
        // without letting vertices of nearby rivers cross. Its strength follows
        // flatness averaged over 3 x 3 nodes, so it fades out smoothly towards
        // hills. Where it moves a river off its valley floor, the rasterizer's
        // valley carving follows the river.
        // (Averaged over RIVER nodes only: hillside nodes next to a lowland river
        // are steep and would otherwise cancel the effect.)
        float[] flatAvg = new float[n];
        for (int c = 0; c < n; c++) {
            if (halfWidth[c] <= 0) continue;
            int i = c % w, j = c / w;
            double s = 0;
            int cnt = 0;
            for (int dj = -1; dj <= 1; dj++) {
                for (int di = -1; di <= 1; di++) {
                    int ni = i + di, nj = j + dj;
                    if (ni < 0 || nj < 0 || ni >= w || nj >= h) continue;
                    int q = nj * w + ni;
                    if (halfWidth[q] <= 0) continue;
                    s += flat[q];
                    cnt++;
                }
            }
            flatAvg[c] = (float) (s / cnt);
        }
        for (int c = 0; c < n; c++) {
            int i = c % w, j = c / w;
            double jx = 0, jz = 0;
            if (!flow.isOcean(c)) {
                long hsh = Hash.of(seed ^ 0x5249564552L, gi0 + i, gj0 + j);
                // At most 0.45: beyond that neighbouring vertices could swap places.
                double amount = Math.min(0.45, p.jitter * (1.0 - 0.4 * flat[c]));
                jx = Hash.signed(hsh) * amount;
                jz = Hash.signed(Hash.mix(hsh)) * amount;
            }
            px[c] = (float) ((i + 0.5 + jx) * cellSize);
            pz[c] = (float) ((j + 0.5 + jz) * cellSize);
        }
        float[] tx = new float[n], tz = new float[n];
        for (int it = 0; it < p.smoothIterations; it++) {
            System.arraycopy(px, 0, tx, 0, n);
            System.arraycopy(pz, 0, tz, 0, n);
            for (int c : flow.order) {
                if (halfWidth[c] <= 0) continue;
                int up = mainDonor[c];
                if (up < 0 || halfWidth[up] <= 0) up = c;
                int down = flow.receiver[c];
                if (down < 0) down = c;
                float side = 0.25f - 0.1f * flat[c];           // jitter only: the meanders come after
                px[c] = side * tx[up] + (1 - 2 * side) * tx[c] + side * tx[down];
                pz[c] = side * tz[up] + (1 - 2 * side) * tz[c] + side * tz[down];
            }
        }
        float[] wide = wideBends(flatAvg);
        for (int c = 0; c < n; c++) {
            curviness[c] = (float) (0.3 + 0.7 * flatAvg[c]);   // flat rivers curve fully, mountain streams a little
            double m = p.meander * flatAvg[c] * (1 - wide[c]);  // (wide rivers: their own bends, wideBends)
            if (m <= 0 || flow.isOcean(c)) continue;
            int i = c % w, j = c / w;
            px[c] += (float) (m * cellSize * Noise.simplex(seed ^ 0x4D45414EL, (gi0 + i) / MEANDER_WAVELENGTH, (gj0 + j) / MEANDER_WAVELENGTH));
            pz[c] += (float) (m * cellSize * Noise.simplex(seed ^ 0x44455221L, (gi0 + i) / MEANDER_WAVELENGTH, (gj0 + j) / MEANDER_WAVELENGTH));
        }
        // Small meanders: each edge on flat ground swings to one side and back
        // (a half sine wave), the side alternating from edge to edge along the
        // river (parity counted up from the mouth), so the river weaves with
        // meanders two edges long and still meets each vertex without a corner.
        // Their size varies smoothly along the river (noise ~3 nodes across).
        // (A window of a larger routing brings the parities counted there,
        // FlowField.parity: counted in the window, they flipped wherever the
        // two windows at a plate-world border saw a river leave at different
        // places, and the river jogged sideways at the border.)
        byte[] parity = flow.parity;
        if (parity == null) {
            parity = new byte[n];
            for (int c : flow.order) {
                int r = flow.receiver[c];
                parity[c] = (r < 0 || flow.isOcean(r)) ? 0 : (byte) (1 - parity[r]);
            }
        }
        for (int c = 0; c < n; c++) {
            if (halfWidth[c] <= 0 || flow.isOcean(c)) continue;
            int i = c % w, j = c / w;
            // Global indices (gi0, gj0: 0 unless given), so overlapping grids agree.
            double size = 0.6 + 0.4 * Noise.simplex(seed ^ 0x57494747L, (gi0 + i) / 3.0, (gj0 + j) / 3.0);
            // (none on wide rivers: one a vertex long beaded their banks)
            wiggle[c] = (float) ((parity[c] == 0 ? 1 : -1) * flatAvg[c] * size * (1 - wide[c]));
        }
    }

    /**
     * Bends as big as the river (the user, 2026-12-19, seed 8103489520678598955 at -10407
     * -14890: big rivers "turn too fast for something of their size ... curves stop existing
     * and only the general path of the river remains"). The vertices sit 16 blocks apart
     * and every river had the same meanders, 80 blocks long: on a river 30 to 60 blocks
     * wide those were kinks shorter than it is wide. On wide rivers (half width
     * WIDE_HW0 .. WIDE_HW1, in full from there):
     *   1. the vertices are smoothed further along the river (WIDE_PASSES), taking out
     *      the turns of the node grid;
     *   2. the river and the ground round it are moved by a smooth field WIDE_WAVE
     *      widths across and WIDE_AMP widths strong, so the river swings in bends about
     *      12 widths long (as real rivers do). The field moves every vertex within reach
     *      of the river (fading out over WIDE_REACH widths), its tributaries' last
     *      vertices too, so they still meet it and nothing crosses it. Its size and
     *      wavelength are spread from the river and blurred, so they change slowly and
     *      the field never folds. Hashed from global indices, as the meanders.
     * Not lakes or the sea, nor the last vertex before the sea. Returns the share
     * (0 .. 1) of each node that is a wide river's (the small meanders give way).
     */
    private float[] wideBends(float[] flatAvg) {
        int n = w * h;
        float[] wide = new float[n];
        boolean any = false;
        for (int c = 0; c < n; c++) {
            if (halfWidth[c] <= 0 || flow.isOcean(c) || lakeId[c] >= 0) continue;
            int r = flow.receiver[c];
            if (r < 0 || flow.isOcean(r)) continue;
            wide[c] = (float) Noise.smoothstep(WIDE_HW0, WIDE_HW1, halfWidth[c]);
            any |= wide[c] > 0;
        }
        if (!any) return wide;
        // 1. smoothing along the river
        float[] tx = new float[n], tz = new float[n];
        for (int it = 0; it < WIDE_PASSES; it++) {
            System.arraycopy(px, 0, tx, 0, n);
            System.arraycopy(pz, 0, tz, 0, n);
            for (int c = 0; c < n; c++) {
                if (wide[c] <= 0) continue;
                int up = mainDonor[c];
                if (up < 0 || halfWidth[up] <= 0) up = c;
                int down = flow.receiver[c];
                float side = 0.3f * wide[c];
                px[c] = side * tx[up] + (1 - 2 * side) * tx[c] + side * tx[down];
                pz[c] = side * tz[up] + (1 - 2 * side) * tz[c] + side * tz[down];
            }
        }
        // 2. the bend field: strength (0..1) and the river's full width, spread round each wide river node
        // and the direction across the river (moving the vertices along it too bunched them
        // up where the field pushed against the flow, a blob on the river)
        float[] str = new float[n], wid = new float[n], nrx = new float[n], nrz = new float[n];
        int reachMax = WIDE_REACH_MAX;
        for (int c = 0; c < n; c++) {
            if (wide[c] <= 0) continue;
            int up = mainDonor[c];
            if (up < 0 || halfWidth[up] <= 0) up = c;
            int down = flow.receiver[c];
            double fx = px[down] - px[up], fz = pz[down] - pz[up], fl = Math.hypot(fx, fz);
            if (fl < 1e-6) continue;
            float ax = (float) (-fz / fl), az = (float) (fx / fl);
            double W = 2 * halfWidth[c];
            double R = Math.min(reachMax, Math.max(2.0, WIDE_REACH * W / cellSize));
            int ci = c % w, cj = c / w, ri = (int) Math.ceil(R);
            for (int dj = -ri; dj <= ri; dj++) for (int di = -ri; di <= ri; di++) {
                int i = ci + di, j = cj + dj;
                if (i < 0 || j < 0 || i >= w || j >= h) continue;
                double d = Math.hypot(di, dj);
                if (d >= R) continue;
                double f = wide[c] * (1 - Noise.smoothstep(0.5 * R, R, d));
                int q = j * w + i;
                if (f > str[q]) { str[q] = (float) f; wid[q] = (float) W; nrx[q] = ax; nrz[q] = az; }
            }
        }
        // blurred (3 x 3, twice), the width and direction weighted by the strength
        float[] s2 = new float[n], w2 = new float[n], x2 = new float[n], z2 = new float[n];
        for (int pass = 0; pass < 2; pass++) {
            for (int c = 0; c < n; c++) {
                int i = c % w, j = c / w;
                double ss = 0, ww = 0, xx = 0, zz = 0, cnt = 0;
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                    int ii = i + di, jj = j + dj;
                    if (ii < 0 || jj < 0 || ii >= w || jj >= h) continue;
                    int q = jj * w + ii;
                    ss += str[q]; ww += str[q] * wid[q]; xx += str[q] * nrx[q]; zz += str[q] * nrz[q]; cnt++;
                }
                s2[c] = (float) (ss / cnt);
                w2[c] = ss > 1e-6 ? (float) (ww / ss) : 0f;
                double l = Math.hypot(xx, zz);
                x2[c] = l > 1e-9 ? (float) (xx / l) : 0f;
                z2[c] = l > 1e-9 ? (float) (zz / l) : 0f;
            }
            System.arraycopy(s2, 0, str, 0, n);
            System.arraycopy(w2, 0, wid, 0, n);
            System.arraycopy(x2, 0, nrx, 0, n);
            System.arraycopy(z2, 0, nrz, 0, n);
        }
        // Held still at lakes, the sea and mouths, easing in over WIDE_ANCHOR nodes (else the river
        // jogged sideways where it reached them): nodes' 8-step distance to the nearest of them.
        int[] dist = new int[n];
        java.util.Arrays.fill(dist, Integer.MAX_VALUE);
        int[] queue = new int[n];
        int head = 0, tail = 0;
        for (int c = 0; c < n; c++) {
            int r = flow.receiver[c];
            // ... and on land at the sea's level (a delta's plain: its braid's lanes leave the river
            // where Deltas.routeThrough laid it, and a bend there took it away from them).
            boolean anchor = flow.isOcean(c) || lakeId[c] >= 0 || (halfWidth[c] > 0 && (r < 0 || flow.isOcean(r)))
                || (halfWidth[c] > 0 && terrain[c] < WIDE_FLAT);
            if (anchor) { dist[c] = 0; queue[tail++] = c; }
        }
        while (head < tail) {
            int c = queue[head++], i = c % w, j = c / w;
            if (dist[c] >= WIDE_ANCHOR) continue;
            for (int k = 0; k < 8; k++) {
                int ii = i + FlowRouter.DX[k], jj = j + FlowRouter.DZ[k];
                if (ii < 0 || jj < 0 || ii >= w || jj >= h) continue;
                int q = jj * w + ii;
                if (dist[q] <= dist[c] + 1) continue;
                dist[q] = dist[c] + 1;
                queue[tail++] = q;
            }
        }
        // The scale follows the width through fixed bands (WIDE_BAND0 nodes, times sqrt 2 each),
        // the two nearest blended: a scale read straight from the width jumped wherever the width
        // changed (the noise is read so far from its origin that a small change of scale moves it
        // a whole wave).
        for (int c = 0; c < n; c++) {
            if (str[c] <= 0 || wid[c] <= 0 || dist[c] == 0) continue;
            double hold = dist[c] >= WIDE_ANCHOR ? 1 : Noise.smoothstep(0, WIDE_ANCHOR, dist[c]);
            double amp = WIDE_AMP * wid[c] * str[c] * hold * (0.5 + 0.5 * flatAvg[c]);
            double t = Math.max(0, Math.log(WIDE_WAVE * wid[c] / cellSize / WIDE_BAND0) / Math.log(Math.sqrt(2)));
            int k = (int) Math.floor(t);
            double f = t - k;
            // read at the vertex, not its node: a river's nodes step from side to side, and the
            // field's slope across the river turned those steps into jogs
            double gx = gi0 + px[c] / cellSize, gz = gj0 + pz[c] / cellSize;
            double s = 0;
            for (int q = 0; q < 2; q++) {
                double wt = q == 0 ? 1 - f : f, lam = WIDE_BAND0 * Math.pow(Math.sqrt(2), k + q);
                if (wt <= 0) continue;
                s += wt * Noise.simplex(Hash.mix(seed ^ 0x57494445L ^ (k + q)), gx / lam, gz / lam);
            }
            px[c] += (float) (amp * s * nrx[c]);
            pz[c] += (float) (amp * s * nrz[c]);
        }
        return wide;
    }

    /**
     * wideBends: half widths (blocks) over which a river becomes wide; the bend field's
     * scale (river widths: about 12 widths from bend to bend; through bands from WIDE_BAND0
     * nodes), its strength (river widths) and its reach round the river (widths, at most
     * WIDE_REACH_MAX nodes); the smoothing passes; how many nodes it eases in from lakes,
     * the sea and mouths.
     */
    static final double WIDE_HW0 = 6.0, WIDE_HW1 = 14.0, WIDE_WAVE = 12.0, WIDE_AMP = 3.0, WIDE_BAND0 = 8.0, WIDE_REACH = 2.5;
    /** Rivers on land under this (blocks over the sea: delta plains) are held still like those at the sea (wideBends). */
    static final double WIDE_FLAT = 1.0;
    static final int WIDE_PASSES = 14, WIDE_REACH_MAX = 10, WIDE_ANCHOR = 12;

    /**
     * Sideways size of an edge's small meander (see wiggle) as a share of the
     * edge's length, at full flatness: a half wave this high bends the river
     * up to about 35 degrees from its course.
     */
    static final double WIGGLE_SHARE = 0.22;

    /** Curved edges get a polyline point about every this many blocks (at least 2 pieces, at most 12). */
    static final double CURVE_STEP = 4.0;

    /**
     * Shapes the centre line of the edge leaving a: a cubic Hermite curve from
     * vertex A to vertex B whose tangent at A points along the river through A
     * (from the main upstream vertex to B) and at B along the river through B
     * (from A to the vertex after B), both as long as the edge: a
     * Catmull-Rom-like spline, so consecutive edges join without a corner.
     * At a river's source, mouth or a lake inflow the tangent is the edge
     * itself. bend blends between the straight edge (0) and the curve (1).
     * Writes curveX/Z/T and arcLen.
     */
    private void shapeCurve(int a, double bend) {
        int b = flow.receiver[a];
        double ax = px[a], az = pz[a], bx = px[b], bz = pz[b];
        double cx = bx - ax, cz = bz - az, chord = Math.max(1e-6, Math.hypot(cx, cz));
        double t0x = cx, t0z = cz, t1x = cx, t1z = cz;
        int up = mainDonor[a];
        if (up >= 0 && hasEdge(up)) { t0x = bx - px[up]; t0z = bz - pz[up]; }
        if (!flow.isOcean(b) && lakeId[b] < 0 && hasEdge(b)) {
            int nb = flow.receiver[b];
            t1x = px[nb] - ax;
            t1z = pz[nb] - az;
        }
        double l0 = Math.max(1e-6, Math.hypot(t0x, t0z)), l1 = Math.max(1e-6, Math.hypot(t1x, t1z));
        t0x *= chord / l0; t0z *= chord / l0;
        t1x *= chord / l1; t1z *= chord / l1;
        int o = curveStart[a], cnt = curveCount[a];
        double len = 0, lastX = ax, lastZ = az;
        // Small meander: half a sine wave sideways (0 at both vertices). Natural
        // meanders are about 11 channel widths long; these are two edges long,
        // so they fade out on rivers wide for that (full below about a quarter
        // of the edge length wide, a sixth of it from 2/3 of the edge length):
        // there a squiggle would look drawn on, and the broad bends remain.
        double width = halfWidth[a] + endWidth(a, b);
        double fit = Math.max(0.15, Math.min(1.0, (2.0 * chord / Math.max(1.0, width) - 2.0) / 4.0));
        double wig = bend * WIGGLE_SHARE * chord * wiggle[a] * fit;
        if (lakeId[a] >= 0 || lakeId[b] >= 0 || flow.isOcean(b)) wig = 0;   // not through lakes or at a mouth
        for (int i = 0; i < cnt; i++) {
            double s = (double) i / (cnt - 1), s2 = s * s, s3 = s2 * s;
            double h00 = 2 * s3 - 3 * s2 + 1, h10 = s3 - 2 * s2 + s, h01 = -2 * s3 + 3 * s2, h11 = s3 - s2;
            double hx = h00 * ax + h10 * t0x + h01 * bx + h11 * t1x, hz = h00 * az + h10 * t0z + h01 * bz + h11 * t1z;
            if (wig != 0) {
                // Sideways = across the curve's own direction there (its derivative).
                double dhx = (6 * s2 - 6 * s) * ax + (3 * s2 - 4 * s + 1) * t0x + (-6 * s2 + 6 * s) * bx + (3 * s2 - 2 * s) * t1x;
                double dhz = (6 * s2 - 6 * s) * az + (3 * s2 - 4 * s + 1) * t0z + (-6 * s2 + 6 * s) * bz + (3 * s2 - 2 * s) * t1z;
                double dl = Math.max(1e-9, Math.hypot(dhx, dhz)), off = wig * StrictMath.sin(Math.PI * s);
                hx += -dhz / dl * off;
                hz += dhx / dl * off;
            }
            double sx = ax + cx * s, sz = az + cz * s;                   // the straight edge
            double x = sx + bend * (hx - sx), z = sz + bend * (hz - sz);
            if (i == 0) { x = ax; z = az; }
            if (i == cnt - 1) { x = bx; z = bz; }
            len += Math.hypot(x - lastX, z - lastZ);
            curveX[o + i] = (float) x;
            curveZ[o + i] = (float) z;
            curveT[o + i] = (float) len;
            lastX = x;
            lastZ = z;
        }
        len = Math.max(1e-6, len);
        for (int i = 0; i < cnt; i++) curveT[o + i] = (float) (curveT[o + i] / len);
        curveT[o + cnt - 1] = 1f;
        arcLen[a] = (float) len;
    }

    /** Point at share t (0..1) of the length of the edge leaving a, and its unit direction: out = {x, z, dx, dz}. */
    public void curvePoint(int a, double t, double[] out) {
        int o = curveStart[a], cnt = curveCount[a];
        int i = 0;
        while (i < cnt - 2 && curveT[o + i + 1] < t) i++;
        double t0 = curveT[o + i], t1 = curveT[o + i + 1], f = t1 > t0 ? (t - t0) / (t1 - t0) : 0;
        f = f < 0 ? 0 : (f > 1 ? 1 : f);
        double x0 = curveX[o + i], z0 = curveZ[o + i], dx = curveX[o + i + 1] - x0, dz = curveZ[o + i + 1] - z0;
        double l = Math.max(1e-9, Math.hypot(dx, dz));
        out[0] = x0 + dx * f;
        out[1] = z0 + dz * f;
        out[2] = dx / l;
        out[3] = dz / l;
    }

    /** Length (blocks) of the edge leaving a, along its curve. */
    public double edgeLength(int a) {
        return arcLen[a];
    }

    /** Distance (blocks) from grid-local (x, z) to the centre line of the edge leaving a. */
    public double centreLineDistance(int a, double x, double z) {
        int o = curveStart[a], cnt = curveCount[a];
        double best = Double.MAX_VALUE;
        for (int i = 0; i < cnt - 1; i++) {
            double x0 = curveX[o + i], z0 = curveZ[o + i], dx = curveX[o + i + 1] - x0, dz = curveZ[o + i + 1] - z0;
            double l2 = dx * dx + dz * dz;
            double f = l2 > 0 ? ((x - x0) * dx + (z - z0) * dz) / l2 : 0;
            f = f < 0 ? 0 : (f > 1 ? 1 : f);
            double ex = x - (x0 + dx * f), ez = z - (z0 + dz * f);
            best = Math.min(best, ex * ex + ez * ez);
        }
        return Math.sqrt(best);
    }

    /**
     * The steps of an edge are nested axis-aligned quadrants (see Edge), which
     * needs their apexes, now on the curve, to move the same way in x and in z
     * as the straight edge does. A strongly bending edge with two or more
     * steps can break that; it is bent less (half, then not at all). Mostly
     * steep streams, where edges bend little anyway. Its bank profile was taken
     * along the full curve; the difference is a block at most.
     */
    private void straightenWhereStepsCross() {
        double[] pt = new double[4];
        for (int a = 0; a < w * h; a++) {
            if (!hasEdge(a) || schedCount[a] < 2) continue;
            int b = flow.receiver[a];
            int sx = px[b] - px[a] >= 0 ? 1 : -1, sz = pz[b] - pz[a] >= 0 ? 1 : -1;
            for (double bend = curviness[a]; ; bend = bend > 0.2 ? bend * 0.5 : 0) {
                boolean ok = true;
                double lx = 0, lz = 0;
                for (int k = 0; k < schedCount[a] && ok; k++) {
                    curvePoint(a, schedT[schedStart[a] + k], pt);
                    if (k > 0 && ((pt[0] - lx) * sx < -1e-6 || (pt[1] - lz) * sz < -1e-6)) ok = false;
                    lx = pt[0];
                    lz = pt[1];
                }
                if (ok || bend == 0) break;
                shapeCurve(a, bend > 0.2 ? bend * 0.5 : 0);
            }
        }
    }

    // ---------------------------------------------------------------------
    // Water level fix-up
    // ---------------------------------------------------------------------

    /** Rivers at least this half wide get their steps moved out of bends (stepsOutOfBends). */
    static final double BEND_STEP_HW = 6.0;

    /**
     * Steps of wide rivers off the edge just after a bend (the user, 2026-12-18,
     * seed -83105438048507480 at -511 63 264 and -494 65 325: "there is a one
     * block pillar in the middle of the river"). A step's line across the river
     * runs along x or z by its edge's main direction (Edge); where the edge
     * before it ran along the other axis, that line ran along the upstream
     * channel instead of across it, and the lower water reached up one half of
     * the wide channel (the junction square, RiverRasterizer) and ended inside
     * the water: its last column had higher water on two sides, which only a
     * rock column can hold (SealPass I3). The node at the bend takes the lower
     * level, so the step comes on the edge before it, whose line crosses the
     * channel bank to bank. Downstream first, so it moves on up while the
     * edges keep turning. Only for drops below a waterfall's, on rivers
     * BEND_STEP_HW half wide or more (narrow ones end their steps at the banks).
     */
    private void stepsOutOfBends() {
        for (int c : flow.order) {
            int r = flow.receiver[c];
            if (r < 0 || flow.isOcean(r) || lakeId[c] >= 0 || lakeId[r] >= 0 || !hasEdge(c) || halfWidth[c] < BEND_STEP_HW) continue;
            int drop = level[c] - level[r];
            if (drop <= 0 || drop >= FALL_MIN) continue;
            int d = mainDonor[c];
            if (d < 0 || !hasEdge(d) || lakeId[d] >= 0 || level[d] != level[c]) continue;
            boolean alongC = Math.abs(px[r] - px[c]) >= Math.abs(pz[r] - pz[c]);
            boolean alongD = Math.abs(px[c] - px[d]) >= Math.abs(pz[c] - pz[d]);
            if (alongC != alongD) level[c] = level[r];
        }
    }

    /**
     * A small stream that joins a much wider river over an edge shorter than
     * the big river's half width has no room for a level change before it is
     * inside the big river's water. Such a node takes its receiver's level.
     * Processing is downstream-first, so the rule cascades correctly.
     */
    private void drownShortTributaries() {
        for (int c : flow.order) {
            int r = flow.receiver[c];
            if (r < 0 || flow.isOcean(r)) continue;
            if (level[c] < level[r]) level[c] = level[r]; // cannot happen; kept as a guard
            if (lakeId[c] >= 0) continue;
            if (halfWidth[c] > 0 && halfWidth[r] > 1.5f * halfWidth[c] && lipEnd(c, r) < LIP_START) {
                level[c] = level[r];
            }
        }
    }

    /**
     * Small drops become slopes (RiverParams.gentleSteps; the user,
     * 2026-11-27, seed -5173628293607829914 at -1205 2111: "turn all 5 block
     * or under waterfalls into a slope"). An edge can only hold as many
     * 1-block steps as fit in its step zone (zoneStart .. zoneEnd, clear of
     * the junctions at both ends) SLOPE_SPACING apart; on short, steep edges
     * (there: 4 blocks down over 15, a zone of 4 blocks) the rest of the drop
     * came as one 3-4 block step. So, downstream first, a node's level is
     * lowered until its edge drops no more than it can hold, by at most
     * SLOPE_LOWER blocks: the excess moves up the river to edges with room
     * to spare. Lowering is always safe (banks that held the higher water
     * hold the lower); the channel is cut that much deeper. Only edges
     * dropping SLOPE_MAX blocks or less to begin with: falls stay falls; not
     * lake nodes (their level is the lake's) nor edges into the sea.
     * Rejected: steps closer to the junctions (the junction zones keep a
     * step's V clear of the water of the edges meeting there).
     */
    private void spreadDrops(double[] lenOf, double[][] prof) {
        int[] orig = level.clone();
        for (int c : flow.order) {
            int r = flow.receiver[c];
            if (r < 0 || flow.isOcean(r) || lakeId[c] >= 0 || halfWidth[c] <= 0 || lenOf[c] <= 0 || prof[c] == null) continue;
            // Not next to a lake: a step brought up to a lake's outlet left the
            // lake's stray shore columns as single sealed blocks in the river
            // below it (the user: "weird pillars", seed -5173628293607829914 at
            // -1154 93 2110 and -1153 93 2108).
            if (lakeNodeDist[c] <= SLOPE_LAKE_KEEP) continue;
            int drop0 = orig[c] - orig[r];
            if (drop0 > SLOPE_MAX) continue;                                 // a fall: stays (any lowering below adds to it)
            double len = lenOf[c];
            double t0 = zoneStart(c, len), t1 = zoneEnd(c, r, len);
            if (t1 < t0) t0 = t1 = 0.5 * (t0 + t1);
            // Candidate steps SLOPE_SPACING apart over the zone. 1-block steps
            // all the way down need, at each candidate j, the water after it
            // (top - j - 1) held by the banks from there on (as computeSchedules
            // reads them: up to the next candidate plus a half width and
            // STEP_BANK_MARGIN), and the last one reaching the receiver.
            int k = Math.max(1, (int) Math.floor((t1 - t0) * len / SLOPE_SPACING) + 1);
            int top = level[r] + k;
            for (int j = 0; j < k; j++) {
                double tj = k == 1 ? t0 : t0 + (t1 - t0) * j / (k - 1);
                double tn = j + 1 < k ? t0 + (t1 - t0) * (j + 1) / (k - 1) : 1.0;
                double hw = halfWidth[c] + (endWidth(c, r) - halfWidth[c]) * tn;
                int bank = (int) Math.floor(minProfile(prof[c], len, tj * len, Math.min(len, tn * len + STEP_BANK_MARGIN + hw)));
                top = Math.min(top, bank + j + 1);
            }
            int want = Math.min(level[c], top);
            level[c] = Math.max(orig[c] - SLOPE_LOWER, Math.max(level[r], want));
        }
        // No new falls: upstream first, a node comes back up (never above its
        // own level) until no edge into it drops more than SLOPE_MAX, or than
        // it did before. Where the lowering ran out, at a lake's outlet (lake
        // levels are fixed) or a source, its height gathered as one fall: 10
        // blocks at the user's lake, whose pool cut the lake's rim into
        // pillars of dirt (the user: "has dirt pillars inside it"). Now what
        // the steps cannot take stays as drops of SLOPE_MAX or less.
        for (int q = flow.order.length - 1; q >= 0; q--) {
            int c = flow.order[q];
            if (lakeId[c] >= 0 || level[c] >= orig[c]) continue;
            int ci = c % w, cj = c / w, need = level[c];
            for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                int ii = ci + di, jj = cj + dj;
                if ((di == 0 && dj == 0) || ii < 0 || jj < 0 || ii >= w || jj >= h) continue;
                int d = jj * w + ii;
                if (flow.receiver[d] != c || halfWidth[d] <= 0) continue;
                need = Math.max(need, level[d] - Math.max(SLOPE_MAX, orig[d] - orig[c]));
            }
            level[c] = Math.min(orig[c], need);
        }
    }

    /**
     * spreadDrops: 1-block steps at least this far apart (blocks); a node
     * lowered at most SLOPE_LOWER blocks. 4 at first: on the user's river
     * (about 100 blocks falling 1 in 4) the lowering ran out before the
     * steep stretch was over, and nothing changed. With 10 the whole stretch
     * became 1-block steps, and the height left over gathered at its head,
     * a lake's outlet (lake levels are fixed), as one 10-block waterfall
     * whose pool cut the lake's rim into pillars; spreadDrops' second pass
     * now keeps every drop at SLOPE_MAX or less (two 5-block drops there).
     */
    static final double SLOPE_SPACING = 1.0;   // 2 at first; the user: "just make them drop every 1-2 blocks"
    /** spreadDrops leaves nodes within this many node spacings of a lake alone. */
    static final double SLOPE_LAKE_KEEP = 2.0;
    static final int SLOPE_LOWER = 10;

    static final double LIP_START = 0.30, LIP_END = 0.70;

    /** Largest edge parameter at which a level change may sit, given the receiver's channel width. */
    private double lipEnd(int a, int r) {
        double ex = px[r] - px[a], ez = pz[r] - pz[a];
        double len = Math.sqrt(ex * ex + ez * ez);
        if (halfWidth[r] > 1.5f * halfWidth[a]) return Math.min(LIP_END, 1.0 - (halfWidth[r] + 2.0) / Math.max(len, 1e-6));
        return LIP_END;
    }

    private void computeStrahler() {
        int n = w * h;
        byte[] maxIn = new byte[n], cntIn = new byte[n];
        for (int k = flow.order.length - 1; k >= 0; k--) {
            int c = flow.order[k];
            if (halfWidth[c] <= 0) continue;
            int s = maxIn[c] == 0 ? 1 : maxIn[c] + (cntIn[c] >= 2 ? 1 : 0);
            strahler[c] = (byte) Math.min(s, 100);
            int r = flow.receiver[c];
            if (r < 0 || flow.isOcean(r)) continue;
            if (strahler[c] > maxIn[r]) { maxIn[r] = strahler[c]; cntIn[r] = 1; }
            else if (strahler[c] == maxIn[r] && cntIn[r] < 2) cntIn[r]++;
        }
    }

    // ---------------------------------------------------------------------
    // Edges
    // ---------------------------------------------------------------------

    /** True if the link from node a to its receiver gets a carved channel. */
    public boolean hasEdge(int a) {
        if (halfWidth[a] <= 0) return false;
        int r = flow.receiver[a];
        if (r < 0) return false;
        // Links inside a lake are carved too, at the lake's level (all nodes of a
        // lake share one level, so such an edge has no lip). They used to be
        // skipped as "under the lake surface", but the lake surface only exists
        // where the smooth terrain is below the lake level. In a narrow valley
        // the terrain spline rises above it, the lake stayed dry there, and the
        // river had a gap ("river disappears between mountains / at a lake").
        // The carved channel guarantees an unbroken water path through any lake.
        return true;
    }

    /**
     * Geometry of one river edge, from node A (upstream) to node B (its
     * receiver). Mutable scratch object; filled by {@link #edge}.
     *
     * STEPS. Along the edge the STILL water level goes from la to lb in steps
     * whose positions come from the edge's schedule (see computeSchedules): a
     * step sits where the natural ground beside the river drops, so still water
     * never stands above its banks and no terrain has to be built up.
     * Bed, banks and valley are shaped from the still level only.
     *
     * 1. SHAPE. The still water ABOVE step k is an axis-aligned quadrant whose
     *    corner (the apex, on the centre line) points downstream:
     *        above  <=>  (x - apexX) * sx < offX  and  (z - apexZ) * sz < offZ.
     *    Any block outside a quadrant touches at most one block inside it, so
     *    no block below the step ever has two still-water neighbours above it.
     *    That is what stops Minecraft's "two sources make a source" rule from
     *    letting the upper level spread downstream (invariant I3). On a
     *    diagonal river the quadrant's two arms form a V across the channel;
     *    on an axis-parallel river offX or offZ pushes one arm outside the
     *    channel and the step is a straight line across it. Quadrants of later
     *    steps contain those of earlier ones. The centre line is the edge's
     *    curve (shapeCurve); the quadrants keep the straight A-B direction,
     *    and straightenWhereStepsCross keeps their apexes in order.
     *
     * 2. FLOWING WATER. Below a step of one block, the higher creek does not
     *    end abruptly: its top layer continues as FLOWING water over the lower
     *    still water, Minecraft level D at D block steps from the quadrant
     *    (D = 1..7), so the surface sinks gradually. Flowing water standing on
     *    water never spreads sideways in Minecraft, so it needs no banks.
     *    This is also exactly the state Minecraft's own water would settle into.
     *
     * 3. Steps of two or more blocks (steep streams) get only the first column
     *    (D = 1): a flowing block with falling water under it down to the lower
     *    pool, i.e. a small waterfall.
     */
    public static final class Edge {
        public int a, b;
        public double ax, az, bx, bz;   // endpoints, blocks from grid origin
        public double ex, ez, len2;     // direction and squared length of the straight line A-B (step orientation)
        public double arcLen;           // length along the curved centre line
        float[] cX, cZ, cT;             // the network's curve arrays, entries cOff .. cOff + cCnt - 1 (see RiverNetwork.curveX)
        int cOff, cCnt;
        double[] apexX = new double[4], apexZ = new double[4];   // apex of each step, on the curve
        /** Result of the last {@link #project} call: share of the edge's length (0 at A, 1 at B) at the nearest centre-line point. */
        public double projT;
        public double wa, wb;           // half widths at A and B ends
        public double da, db;           // depths at A and B ends
        public int la, lb;              // still water levels at A and B
        public boolean alongX;          // dominant axis
        public int lips;                // number of steps (0 if la == lb)
        public int sx, sz;              // sign of the flow direction along x and z
        public double offX, offZ;       // how far each quadrant arm is shifted off the apex
        public int reach;               // flowing water reaches this many block steps below a 1-block step (1..7)
        public int lastReach;           // the same for the last step, which must stop short of node B
        public double minX, maxX, minZ, maxZ; // bounding box including influence

        float[] stepT;                  // schedule arrays of the network, entries stepOff .. stepOff + lips - 1
        int[] stepLevel;
        int stepOff;

        /** Result of the last {@link #levelAt} call: Minecraft level (1..7) of the flowing block on top, 0 = none. */
        public int lastFlow;
        /** Result of the last {@link #levelAt} call: level of the water SURFACE block (the returned level + 1 under flowing water). */
        public int lastTop;

        /** Apex parameter of step k (0 at A, 1 at B). */
        public double stepT(int k) {
            return stepT[stepOff + k];
        }

        /** Still level below step k. */
        public int stepLevel(int k) {
            return stepLevel[stepOff + k];
        }

        /**
         * Still level for carving the valley walls, at edge parameter t (the
         * column's projection onto the centre line): the still level, but each
         * step becomes a slope CARVE_RAMP blocks long on its downstream side and
         * runs across the valley at right angles to the river. Never below the
         * still water at the same place, so the walls hold it; without this the
         * axis-aligned step lines cut straight ledges across the whole valley.
         */
        public double carveLevel(double t) {
            if (lips == 0) return la;
            double lvl = la;
            for (int k = 0; k < lips; k++) {
                double tk = stepT[stepOff + k];
                if (t <= tk) return lvl;
                int lower = stepLevel[stepOff + k];
                // The slope is CARVE_RAMP long, or as long as the water runs to the
                // next step (or to the edge's end), if that is shorter, at least
                // CARVE_RAMP_MIN: on steep reaches steps come every 2-3 blocks, and
                // walls held at the upper level for 8 blocks stood 3-4 blocks above
                // the water (the user, 2026-11-19).
                double next = k + 1 < lips ? stepT[stepOff + k + 1] : 1.0;
                double ramp = Math.max(CARVE_RAMP_MIN, Math.min(CARVE_RAMP, (next - tk) * arcLen)) / Math.max(1e-6, arcLen);
                if (t < tk + ramp) return lvl - (lvl - lower) * (t - tk) / ramp;
                lvl = lower;
            }
            return lvl;
        }

        /**
         * Distance (blocks) from (x, z) to the curved centre line; sets projT
         * to the share of the edge's length at the nearest point.
         */
        public double project(double x, double z) {
            double best = Double.MAX_VALUE, bestT = 0, cross = 0;
            int bi = cOff;
            for (int i = cOff; i < cOff + cCnt - 1; i++) {
                double x0 = cX[i], z0 = cZ[i], dx = cX[i + 1] - x0, dz = cZ[i + 1] - z0;
                double l2 = dx * dx + dz * dz;
                double f = l2 > 0 ? ((x - x0) * dx + (z - z0) * dz) / l2 : 0;
                f = f < 0 ? 0 : (f > 1 ? 1 : f);
                double qx = x - (x0 + dx * f), qz = z - (z0 + dz * f), d2 = qx * qx + qz * qz;
                if (d2 < best) {
                    best = d2;
                    bestT = cT[i] + (cT[i + 1] - cT[i]) * f;
                    cross = dx * qz - dz * qx;
                    bi = i;
                }
            }
            projT = bestT;
            projSide = cross >= 0 ? 1 : -1;
            // Curvature round the nearest segment: the turn from the segment
            // before it to the one after it, over the length between their middles.
            int i0 = Math.max(cOff, bi - 1), i1 = Math.min(cOff + cCnt - 2, bi + 1);
            projBend = 0;
            if (i1 > i0) {
                double ax0 = cX[i0 + 1] - cX[i0], az0 = cZ[i0 + 1] - cZ[i0], ax1 = cX[i1 + 1] - cX[i1], az1 = cZ[i1 + 1] - cZ[i1];
                double l0 = Math.hypot(ax0, az0), l1 = Math.hypot(ax1, az1);
                double span = 0.5 * (l0 + l1) + (i1 - i0 > 1 ? Math.hypot(cX[bi + 1] - cX[bi], cZ[bi + 1] - cZ[bi]) : 0);
                if (l0 > 0 && l1 > 0 && span > 0) projBend = Math.atan2(ax0 * az1 - az0 * ax1, ax0 * ax1 + az0 * az1) / span;
            }
            return Math.sqrt(best);
        }

        /** Result of the last {@link #project} call: the side of the centre line (x, z) is on, +1 or -1 (the same sign as projBend's for the inside of a bend). */
        public int projSide;
        /** Result of the last {@link #project} call: signed curvature of the centre line there (radians per block). */
        public double projBend;

        /** How steep the river is here, blocks of drop per block (RiverNetwork.slopeOf; set by edge and sideEdge). */
        public double slope;

        /**
         * How fast the water runs, 0 .. 1, as in real rivers (Manning's rule):
         * as the square root of the slope and the depth to the power 2/3, so a
         * deep river runs faster than a creek on the same slope. Full at
         * SPEED_FULL slope and SPEED_DEPTH depth (the user, 2026-12-10: "make
         * speed shape rivers as it does in real life").
         */
        public double speed() {
            double d = Math.max(0.5, 0.5 * (da + db));
            return Math.min(1.0, Math.sqrt(Math.max(0, slope) / SPEED_FULL) * Math.pow(d / SPEED_DEPTH, 2.0 / 3.0));
        }

        /**
         * speed() at the edge's ends, averaged with the edge upstream (A) and downstream (B), so what follows
         * the speed (stony banks) blends from edge to edge instead of jumping at their joins; speedAt(t).
         * Side channels: their own speed at both ends.
         */
        public double speedA, speedB;

        /** Speed at edge parameter t (0 at A, 1 at B): from speedA through speed() at the middle to speedB. */
        public double speedAt(double t) {
            double s = speed();
            return t < 0.5 ? speedA + (s - speedA) * 2 * t : s + (speedB - s) * (2 * t - 1);
        }

        /**
         * Free step lines (edges whose every step drops 2+ blocks, see edge()):
         * the straight direction A-B (ux, uz), each step's apex projected on it
         * (sOff), and the line's swing (freeAmp) and noise seed.
         */
        public boolean free;
        /**
         * A delta distributary's piece (sideEdge): the rasterizer gives it a
         * small bank (RiverRasterizer.DIST_BANK_W_*), open past the channel's
         * end at (endX, endZ), grid-local blocks, flowing (endDX, endDZ) there.
         * False for every other edge.
         */
        public boolean distributary;
        public double endX, endZ, endDX, endDZ;
        /** A braid lane's piece (sideEdge; a tide delta's lanes and its net): its side channel; -1 for every other edge. */
        public int braidChannel = -1;
        double ux, uz, freeAmp;
        double[] sOff = new double[4];
        long wseed;

        /** The free step line's offset at (x, z): -freeAmp .. freeAmp, the same for every step of the edge. */
        private double wob(double x, double z) {
            return freeAmp * core.util.Noise.clamp(1.4 * core.util.Noise.fbm(wseed, x / FREE_WAVE, z / FREE_WAVE, 2), -1, 1);
        }

        /** True if (x, z) lies above step k (inside its quadrant, or behind its free line). */
        private boolean above(int k, double x, double z) {
            if (free) return (x - ax) * ux + (z - az) * uz < sOff[k] + wob(x, z);
            return (x - apexX[k]) * sx < offX && (z - apexZ[k]) * sz < offZ;
        }

        /**
         * Still-water level for a column at (x, z): the level that shapes bed
         * and banks. Also sets lastFlow and lastTop (the flowing block that
         * continues the higher creek below a step, if any).
         */
        public int levelAt(double x, double z) {
            lastFlow = 0;
            lastTop = la;
            if (lips == 0) return la;
            // Quadrants are nested, so "above step k" is monotone in k: binary search
            // for the first step the column is above; it has passed all before it.
            int lo = 0, hi = lips;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (above(mid, x, z)) hi = mid; else lo = mid + 1;
            }
            int passed = lo;
            if (passed == 0) return la;
            int k = passed - 1;
            int upper = k == 0 ? la : stepLevel[stepOff + k - 1];
            int lower = stepLevel[stepOff + k];
            lastTop = lower;
            // Block steps from this column into the quadrant of the step it passed last.
            int dist;
            if (free) {
                // Free lines (steps of 2+ blocks only, which carry flowing water one
                // block past the line): next to the line if a 4-neighbour is above it.
                dist = above(k, x + 1, z) || above(k, x - 1, z) || above(k, x, z + 1) || above(k, x, z - 1) ? 1 : 2;
            } else {
                double qa = (x - apexX[k]) * sx - offX, qb = (z - apexZ[k]) * sz - offZ;
                dist = (qa >= 0 ? (int) Math.floor(qa) + 1 : 0) + (qb >= 0 ? (int) Math.floor(qb) + 1 : 0);
            }
            int flowing = upper - lower == 1 ? (passed == lips ? lastReach : reach) : 1;
            if (dist <= flowing) {
                lastFlow = dist;
                lastTop = upper;
            }
            return lower;
        }
    }

    /**
     * Free step lines (Edge.free): swing at most FREE_AMP_MAX blocks (within
     * STEP_BANK_MARGIN, which the bank checks allow past an apex), in waves
     * about FREE_WAVE blocks long.
     */
    static final double FREE_AMP_MAX = 1.5, FREE_WAVE = 4.0;

    /** Valley walls descend over this many blocks below each step (see Edge.carveLevel). */
    static final double CARVE_RAMP = 8.0;
    /** ... but never shorter than this (blocks), where the next step follows closely. */
    static final double CARVE_RAMP_MIN = 2.0;

    /** Size of the meander bends, in nodes (see computePositions). */
    static final double MEANDER_WAVELENGTH = 5.0;

    /** Fills {@code e} with the geometry of the edge leaving node a. Requires hasEdge(a). */
    public void edge(int a, Edge e) {
        int b = flow.receiver[a];
        boolean bOcean = flow.isOcean(b);
        e.distributary = false;                            // (reused scratch: sideEdge may have set it)
        e.braidChannel = -1;
        e.a = a;
        e.b = b;
        e.ax = px[a];
        e.az = pz[a];
        e.bx = px[b];
        e.bz = pz[b];
        e.ex = e.bx - e.ax;
        e.ez = e.bz - e.az;
        e.len2 = Math.max(1e-9, e.ex * e.ex + e.ez * e.ez);
        e.alongX = Math.abs(e.ex) >= Math.abs(e.ez);
        double share = branchShare(a);                 // < 1 along a split reach: the side channel takes the rest
        e.wa = halfWidth[a] * share;
        e.da = share == 1 ? depth[a] : depthForWidth(2 * e.wa);
        e.wb = endWidth(a, b) * share;
        e.db = depthForWidth(2 * e.wb);
        // Step shape (see the class comment of Edge).
        e.sx = e.ex >= 0 ? 1 : -1;
        e.sz = e.ez >= 0 ? 1 : -1;
        double adx = Math.abs(e.ex), adz = Math.abs(e.ez);
        double reach = Math.max(e.wa, e.wb) + 3;              // an arm this far from the apex is outside the channel
        double rx = adx / Math.max(adz, 1e-6), rz = adz / Math.max(adx, 1e-6);
        e.offX = rz > 1 ? reach * Math.min(2, rz - 1) : 0;
        e.offZ = rx > 1 ? reach * Math.min(2, rx - 1) : 0;
        boolean crossX = e.offX < reach, crossZ = e.offZ < reach; // which quadrant boundaries cross the channel
        double alongCentre = (crossX ? adx : 0) + (crossZ ? adz : 0);

        e.la = level[a];
        e.lb = bOcean ? 0 : Math.min(level[b], e.la);
        e.slope = slopeOf(a, e.la - e.lb);
        double own = e.speed();
        int up = mainDonor[a];
        e.speedA = up >= 0 && hasEdge(up) && halfWidth[up] > 0 && lakeId[up] < 0 ? 0.5 * (own + nodeSpeed(up)) : own;
        e.speedB = !bOcean && b >= 0 && hasEdge(b) && halfWidth[b] > 0 && lakeId[b] < 0 ? 0.5 * (own + nodeSpeed(b)) : own;
        e.stepT = schedT;
        e.stepLevel = schedLevel;
        e.stepOff = schedStart[a];
        e.lips = schedCount[a];
        e.reach = Math.max(1, Math.min(7, p.maxRamp + 1));
        e.lastReach = e.reach;
        if (e.lips > 0) {
            // The flowing water of the last step stops 2 blocks before node B,
            // where the next edge's (still) water begins.
            double tLast = schedT[e.stepOff + e.lips - 1];
            e.lastReach = (int) Math.max(1, Math.min(e.reach, Math.floor(alongCentre * (1.0 - tLast)) - 1));
        }
        // Curved centre line, and each step's apex on it.
        e.cX = curveX;
        e.cZ = curveZ;
        e.cT = curveT;
        e.cOff = curveStart[a];
        e.cCnt = curveCount[a];
        e.arcLen = arcLen[a];
        if (e.apexX.length < e.lips) {
            e.apexX = new double[e.lips];
            e.apexZ = new double[e.lips];
        }
        double[] pt = new double[4];
        for (int k = 0; k < e.lips; k++) {
            curvePoint(a, schedT[e.stepOff + k], pt);
            e.apexX[k] = pt[0];
            e.apexZ[k] = pt[1];
        }
        // Free step lines (the user: steps go down "either in lines or in V
        // shapes, but I believe u can be more expressive: neighbouring water
        // sources only turn into full blocks if there is a source of water
        // beneath them"). The quadrant keeps Minecraft from turning the flowing
        // water below a ONE-block step into sources: under that flowing block
        // lies the lower pool, a source. Below a step of two or more blocks the
        // block under the upper level is falling water or air, neither a source
        // nor solid, so no source can form there whatever the line's shape. An
        // edge whose every step drops 2+ blocks gets a line across the river at
        // each apex (perpendicular to A-B), swung back and forth by up to freeAmp
        // blocks by one noise for all its steps, so the lines stay nested.
        // And the upper river's bed must lie above the lower water + 1 (no source
        // beside the level just over it, SealPass.higherSource): every step drops
        // at least the channel's depth + 2.
        e.free = e.lips > 0;
        int needDrop = 2 + (int) Math.ceil(Math.max(e.da, e.db));
        for (int k = 0; k < e.lips && e.free; k++) {
            int upper = k == 0 ? e.la : schedLevel[e.stepOff + k - 1];
            if (upper - schedLevel[e.stepOff + k] < needDrop) e.free = false;
        }
        if (e.free) {
            double l = Math.sqrt(e.len2);
            e.ux = e.ex / l;
            e.uz = e.ez / l;
            e.freeAmp = Math.min(FREE_AMP_MAX, 0.6 + 0.4 * Math.max(e.wa, e.wb));
            e.wseed = seed ^ (0x46524545L + a * 0x9E3779B97F4A7C15L);
            if (e.sOff.length < e.lips) e.sOff = new double[e.lips];
            for (int k = 0; k < e.lips; k++) {
                double s = (e.apexX[k] - e.ax) * e.ux + (e.apexZ[k] - e.az) * e.uz;
                e.sOff[k] = k == 0 ? s : Math.max(s, e.sOff[k - 1] + 0.5);      // in order along the edge
            }
        }
        double r = Math.max(e.wa, e.wb) + p.valleyRadius + 2;
        double x0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, z0 = Double.MAX_VALUE, z1 = -Double.MAX_VALUE;
        for (int i = e.cOff; i < e.cOff + e.cCnt; i++) {
            x0 = Math.min(x0, curveX[i]); x1 = Math.max(x1, curveX[i]);
            z0 = Math.min(z0, curveZ[i]); z1 = Math.max(z1, curveZ[i]);
        }
        e.minX = x0 - r;
        e.maxX = x1 + r;
        e.minZ = z0 - r;
        e.maxZ = z1 + r;
    }

    /** Width factor of the edge leaving a: 1, or less along a split reach (see computeSplits). */
    private double branchShare(int a) {
        float[] s = splits == null ? null : splits.branchScale;
        return s == null || s[a] == 0f ? 1.0 : s[a];
    }

    /** Half width of the channel of the edge leaving node a, at a (narrower than halfWidth[a] along a split reach). */
    public double edgeHalfWidth(int a) {
        return halfWidth[a] * branchShare(a);
    }

    /** Half width of the channel where the edge leaving a reaches its receiver b. */
    private double endWidth(int a, int b) {
        if (flow.isOcean(b)) return halfWidth[a] * 1.6;                                  // river mouth widens
        if (mainDonor[b] == a && halfWidth[b] > 0 && lakeId[b] < 0) return halfWidth[b]; // main stem: grow to the downstream width
        return halfWidth[a] * 1.15;                                                      // tributary or lake inflow: keep own width
    }

    // ---------------------------------------------------------------------
    // Water levels that follow the ground (no built-up banks)
    // ---------------------------------------------------------------------

    /** Natural ground height (blocks relative to sea level) at grid-local block coordinates: what the rasterizer starts from. */
    public interface BaseHeight {
        double at(double lx, double lz);
    }

    /** Banks are sampled this far outside the channel edge (blocks); the lower sample counts. */
    static final double BANK_NEAR = 0.5, BANK_FAR = 1.5;
    /**
     * Bank blocks beside the last still water above a step reach up to this far
     * past the step's apex (blocks), plus one half width: a step line runs along
     * a block axis, so on a river at an angle its ends lie further downstream.
     */
    static final double STEP_BANK_MARGIN = 1.5;
    /** Bank ground is sampled this far apart along an edge (blocks); the base terrain is a smooth spline. */
    static final double PROFILE_SPACING = 2.0;
    /** Candidate step positions are this far apart along an edge (blocks). */
    static final double STEP_SPACING = 1.5;
    /** A drop into the sea of at least this many blocks is one waterfall (computeSchedules) ... */
    public static final int PLUNGE_MIN = 6;
    /** ... which may stand as far as this along the edge (other mouths reach sea level by 0.5). */
    public static final double PLUNGE_END = 0.95;
    /** An inland edge dropping at least this many blocks falls where its banks fall (no even pace): a waterfall. */
    static final int FALL_MIN = 8;
    /** ... where the ground this far outside its channel drops FALL_SIDE_DIP or more too, and FALL_INWARD blocks before (computeSchedules). */
    static final double FALL_SIDE_REACH = 10.0, FALL_INWARD = 20.0;
    static final int FALL_SIDE_DIP = 2;
    /** A fall to the sea's level comes down this many blocks before the last place on its edge (computeSchedules). */
    static final double SEA_FALL_BACK = 14.0;                             // 8 until the user, 2026-12-10: "still need to be brought back a little, like, 5 blocks at least"
    /** 2-block steps are split in two on edges dropping at most 1 block per SPLIT_STEP_GRADE blocks, the first SPLIT_STEP_BACK blocks upstream (computeSchedules). */
    static final double SPLIT_STEP_GRADE = 3.0, SPLIT_STEP_BACK = 5.0;
    /** ... or, with no room upstream, the second half this many blocks downstream (computeSchedules). */
    static final double SPLIT_STEP_AFTER = 3.0;
    /** Drops of 2 .. SLOPE_MAX blocks become slopes of 1-block steps SLOPE_GAP blocks apart (RiverParams.gentleSteps; computeSchedules). */
    static final int SLOPE_MAX = 5;

    /** Drop per block of river at which Edge.speed() is full (1 block every 16). */
    static final double SPEED_FULL = 1.0 / 16.0;
    /** Depth (blocks) at which Edge.speed is full on a SPEED_FULL slope. */
    static final double SPEED_DEPTH = 3.0;
    /** Edges up and down the river over which slopeOf averages. */
    static final int SLOPE_REACH = 2;
    static final boolean STEP_DEBUG = Boolean.getBoolean("step.debug");

    /** True if a is the only node with a channel draining into b, and b is no lake node. */
    private boolean onlyDonor(int a, int b) {
        if (lakeId[b] >= 0) return false;
        int bi = b % w, bj = b / w;
        for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
            int ii = bi + di, jj = bj + dj;
            if ((di == 0 && dj == 0) || ii < 0 || jj < 0 || ii >= w || jj >= h) continue;
            int q = jj * w + ii;
            if (q != a && flow.receiver[q] == b && halfWidth[q] > 0) return false;
        }
        return true;
    }
    static final double SLOPE_GAP = 1.5;
    /**
     * An edge dropping FALL_MIN or more to the sea's level onto land (not into
     * the sea: Coast places those basins) falls all the way where the ground
     * SEA_FALL_REACH blocks outside its channel, on either side, lies
     * SEA_FALL_DIP or more below the water (computeSchedules).
     */
    static final double SEA_FALL_REACH = 8.0;
    static final int SEA_FALL_DIP = 6;
    /** How many nodes up such a drop may move (lowerRidgeMouths). */
    static final int SEA_FALL_UP = 2;

    /**
     * Where an edge drops FALL_MIN or more to the sea's level onto land and
     * the ground SEA_FALL_REACH outside its channel at its start (around its
     * upper node A) already lies SEA_FALL_DIP below A's water, A's level goes
     * down to the sea's: the edge arriving at A then carries the drop, and
     * its schedule (wide banks) puts the fall where the ground falls away.
     * Up to SEA_FALL_UP nodes upstream. Seed 2 at -2442 1001: the river ran
     * at 33 on a ridge (Coast's cliff strip and its own banks) 8-15 blocks
     * over the land beside it, along the whole edge above the one dropping
     * to the sea's level, so moving the step along that edge did not help
     * (the user: "make the waterfall occur earlier"; or else "drop it by a
     * few blocks"). Levels only go down, to the sea's, so water still never
     * runs uphill; a lake's nodes are left alone.
     */
    private void lowerRidgeMouths(double[] lenOf, BaseHeight base) {
        int n = w * h;
        for (int pass = 0; pass < SEA_FALL_UP; pass++) {
            boolean any = false;
            for (int a = 0; a < n; a++) {
                if (!hasEdge(a) || lakeId[a] >= 0 || level[a] <= 0 || lenOf[a] <= 0) continue;
                int b = flow.receiver[a];
                if (b < 0 || flow.isOcean(b) || level[b] > 0 || level[a] - level[b] < FALL_MIN) continue;
                double len = lenOf[a];
                double[] wp = bankProfile(a, b, len, base, SEA_FALL_REACH);
                if (minProfile(wp, len, 0, zoneStart(a, len) * len) <= level[a] - SEA_FALL_DIP) {
                    level[a] = 0;
                    any = true;
                }
            }
            if (!any) break;
        }
    }
    /**
     * The banks a fall into the sea looks ahead at are this many blocks plus
     * half its half width past a step candidate (other steps: STEP_BANK_MARGIN
     * plus the half width), so each fall stands at the edge of the ledge or
     * the basin it drops into (core.terrain.Coast) and not a few blocks before.
     */
    static final double PLUNGE_LOOKAHEAD = 1.0;

    /**
     * Wobble of the walls round a fall into the sea (Coast's ledges and basin,
     * RiverRasterizer's plunge pool): -1 .. 1 (clamped), in blobs about 5
     * blocks across, so the walls bulge out and cut in instead of being
     * circles. Whatever uses it must allow for the full swing: a basin that
     * grew towards the stream's last land node pulled that node's water level
     * down to the sea (seed 0 at -2376 -1224), and the fall moved upstream.
     */
    public static double wallNoise(long seed, double wx, double wz) {
        return core.util.Noise.clamp(core.util.Noise.fbm(seed ^ 0x57414C4CL, wx / 5.0, wz / 5.0, 2) * 1.6, -1, 1);
    }

    /** True if the edge leaving node a falls into the sea as one waterfall (see PLUNGE_MIN). */
    public boolean plunges(int a) {
        if (!hasEdge(a)) return false;
        int b = flow.receiver[a];
        return b >= 0 && flow.isOcean(b) && level[a] >= PLUNGE_MIN;
    }

    /**
     * How far along an edge (blocks from its upper node) the banks hold the
     * upper node's water level: its levels may not exceed the lowest bank up
     * to here (capLevelsToTerrain). Coast keeps its plunge basins beyond it.
     */
    public static double heldStretch(double halfWidth, double len) {
        double z0 = Math.min(0.4, Math.max(0.1, (2.0 * halfWidth + 2.0) / Math.max(len, 1e-6))) * len;
        return z0 + STEP_BANK_MARGIN + halfWidth;
    }

    /**
     * First edge parameter at which a step may sit. Junction at node A: the
     * columns around A belong partly to the edges arriving there, all at A's
     * level, and the V of a step reaches back up to one half width at the
     * channel sides; both must stay clear of each other.
     */
    private double zoneStart(int a, double len) {
        return Math.min(0.4, Math.max(0.1, (2.0 * halfWidth[a] + 2.0) / Math.max(len, 1e-6)));   // as heldStretch
    }

    /** Last edge parameter at which a step may sit (clear of the junction at node B). */
    private double zoneEnd(int a, int b, double len) {
        if (flow.isOcean(b)) return 0.5;                                     // reach sea level before the shore
        if (lakeId[b] >= 0 && lakeId[a] != lakeId[b]) return 0.4;            // reach lake level before the shore
        double end = Math.min(0.85, 1.0 - (halfWidth[b] + 2.0) / Math.max(len, 1e-6));
        // A much wider receiver: the step must also come before its water (see lipEnd).
        return halfWidth[b] > 1.5f * halfWidth[a] ? Math.min(end, lipEnd(a, b)) : end;
    }

    /**
     * Lowest natural ground beside the edge leaving a, every PROFILE_SPACING
     * blocks from A to B (first and last sample exactly at A and B).
     * Both banks, at BANK_NEAR and BANK_FAR outside the channel edge.
     */
    private double[] bankProfile(int a, int b, double len, BaseHeight base) {
        return bankProfile(a, b, len, base, BANK_FAR);
    }

    /** As bankProfile, the banks at BANK_NEAR and `far` blocks outside the channel edge. */
    private double[] bankProfile(int a, int b, double len, BaseHeight base, double far) {
        int m = Math.max(1, (int) Math.ceil(len / PROFILE_SPACING));
        double wa = halfWidth[a], wb = endWidth(a, b);
        double[] prof = new double[m + 1], pt = new double[4];
        for (int i = 0; i <= m; i++) {
            double t = (double) i / m, hw = wa + (wb - wa) * t;
            curvePoint(a, t, pt);                                   // along the curved centre line
            double cx = pt[0], cz = pt[1], nx = -pt[3], nz = pt[2];
            double low = Double.MAX_VALUE;
            for (int s = 0; s < 2; s++) {
                double off = hw + (s == 0 ? BANK_NEAR : far);
                low = Math.min(low, base.at(cx + nx * off, cz + nz * off));
                low = Math.min(low, base.at(cx - nx * off, cz - nz * off));
            }
            prof[i] = low;
        }
        return prof;
    }

    /** Minimum of a bank profile over the distance range [d0, d1] (blocks from A). */
    private static double minProfile(double[] prof, double len, double d0, double d1) {
        int m = prof.length - 1;
        int i0 = Math.max(0, (int) Math.floor(d0 / Math.max(len, 1e-6) * m));
        int i1 = Math.min(m, (int) Math.ceil(d1 / Math.max(len, 1e-6) * m));
        double low = Double.MAX_VALUE;
        for (int i = i0; i <= i1; i++) low = Math.min(low, prof[i]);
        return low;
    }

    /**
     * Lowers node water levels where the natural ground beside the river is
     * lower ("caps"), so that still water never stands above its banks:
     *   a node's level is held from its vertex up to the first possible step
     *   of the edge leaving it, and from the last possible step of each edge
     *   arriving at it; it may not exceed the lowest bank there.
     * Afterwards water must still never run uphill: donors are processed
     * before their receivers and a receiver is lowered to its donor's level
     * where needed. Lakes keep their level, and no river is lowered below a
     * lake (or the sea) it later flows into. Where a level drops below the
     * ground, the river cuts into it (the rasterizer carves bed and valley
     * from the level); nothing is ever built up.
     */
    private void capLevelsToTerrain(double[][] prof, double[] lenOf) {
        int n = w * h;
        double[] cap = new double[n];
        java.util.Arrays.fill(cap, Double.POSITIVE_INFINITY);
        for (int a = 0; a < n; a++) {
            if (prof[a] == null) continue;
            int b = flow.receiver[a];
            double len = lenOf[a], z0 = zoneStart(a, len) * len;
            cap[a] = Math.min(cap[a], minProfile(prof[a], len, 0, z0 + STEP_BANK_MARGIN + halfWidth[a]));
            if (!flow.isOcean(b)) cap[b] = Math.min(cap[b], minProfile(prof[a], len, z0, len));
        }
        // Lowest level each node may have: the level of the next lake downstream
        // (or the sea), and for the first node after a lake outlet the lake's own
        // level: a river leaving a lake starts at the lake level, otherwise its
        // first step would lie inside the lake's water and the lake shore would
        // touch lower river water along a ragged line (rocks, see SealPass I3).
        int[] floorLevel = new int[n];
        for (int c : flow.order) {
            int r = flow.receiver[c];
            if (lakeId[c] >= 0) floorLevel[c] = level[c];
            else floorLevel[c] = (r < 0 || flow.isOcean(r)) ? 0 : floorLevel[r];
        }
        for (int d = 0; d < n; d++) {
            int r = flow.receiver[d];
            if (lakeId[d] >= 0 && r >= 0 && !flow.isOcean(r) && lakeId[r] < 0) floorLevel[r] = Math.max(floorLevel[r], level[d]);
        }
        for (int k = flow.order.length - 1; k >= 0; k--) {      // donors before receivers
            int c = flow.order[k];
            if (lakeId[c] < 0 && cap[c] != Double.POSITIVE_INFINITY) {
                level[c] = Math.max(floorLevel[c], Math.min(level[c], (int) Math.floor(cap[c])));
            }
            int r = flow.receiver[c];
            if (r >= 0 && !flow.isOcean(r) && lakeId[r] < 0 && level[r] > level[c]) level[r] = level[c];
        }
    }

    /**
     * Step schedule of every river edge: where between A and B the still
     * level goes down, and to which level. Candidate positions lie every
     * STEP_SPACING blocks between zoneStart and zoneEnd. At each, the level
     * after it is the lowest of
     *   - the current level;
     *   - the lowest bank between here and the next candidate (plus the bank
     *     beside the step): the step comes where the ground drops;
     *   - an even pace from la to lb, so steps spread over the zone rather
     *     than bunching at its end;
     * and never below lb, which is reached at the last candidate. A step may
     * be several blocks (a waterfall) where the ground falls faster than one
     * block per candidate. The node caps guarantee every value is >= lb.
     */
    private Object[] computeSchedules(double[][] prof, double[] lenOf, double[][] wide, double[][] side) {
        int n = w * h;
        int[] start = new int[n];
        byte[] count = new byte[n];
        float[] ts = new float[4096];
        int[] lv = new int[4096];
        int size = 0;
        for (int a = 0; a < n; a++) {
            if (prof[a] == null) continue;
            int b = flow.receiver[a];
            int la = level[a], lb = flow.isOcean(b) ? 0 : Math.min(level[b], la);
            start[a] = size;
            if (la <= lb) continue;
            double len = lenOf[a];
            int drop = la - lb, cur = la;
            // A stream reaching a cliff coast (core.terrain.Coast: the land
            // stands high right to the cliff edge) falls into the sea in one
            // waterfall where the banks drop, instead of an even staircase
            // cut into the cliff top (the user: a river meeting the cliffs can
            // be a waterfall); it may fall as far as PLUNGE_END along the edge,
            // into the plunge basin Coast cuts beyond the stretch that holds
            // the land node's level.
            boolean plunge = flow.isOcean(b) && drop >= PLUNGE_MIN;
            // Inland, an edge dropping FALL_MIN or more (the edge of a plateau or
            // a cliff) likewise keeps its level until the banks fall and drops
            // there, a waterfall, instead of an even staircase (the user: "many
            // rivers falling from plateaus are still not turning into
            // waterfalls"). On an even slope the banks fall evenly, and the steps
            // still follow them.
            boolean fall = plunge || drop >= FALL_MIN;
            double t0 = zoneStart(a, len), t1 = plunge ? Math.max(zoneEnd(a, b, len), PLUNGE_END) : zoneEnd(a, b, len);
            if (t1 < t0) t0 = t1 = 0.5 * (t0 + t1);
            // Candidates every STEP_SPACING blocks; with gentle steps every
            // SLOPE_SPACING, so a small drop spreads as steps 1-2 blocks apart.
            double spacing = p.gentleSteps ? SLOPE_SPACING : STEP_SPACING;
            int npos = Math.max(1, Math.min(120, (int) Math.floor((t1 - t0) * len / spacing) + 1));
            double skipUntil = -1;                                       // a split 2-block step's second half lies up to here
            for (int j = 0; j < npos; j++) {
                double tj = npos == 1 ? t0 : t0 + (t1 - t0) * j / (npos - 1);
                if (tj <= skipUntil) {
                    if (j < npos - 1) continue;
                    tj = Math.min(1.0, skipUntil + STEP_SPACING / len);          // the last candidate still reaches lb, after it
                }
                double tn = j + 1 < npos ? t0 + (t1 - t0) * (j + 1) / (npos - 1) : 1.0;
                double hw = halfWidth[a] + (endWidth(a, b) - halfWidth[a]) * tn;
                double ahead = plunge ? PLUNGE_LOOKAHEAD + 0.5 * hw : STEP_BANK_MARGIN + hw;
                int bank = (int) Math.floor(minProfile(prof[a], len, tj * len, Math.min(len, tn * len + ahead)));
                int pace = la - (int) Math.floor((j + 1) * (double) drop / npos + 0.5);
                int target = j == npos - 1 ? lb : Math.max(lb, Math.min(cur, fall ? bank : Math.min(bank, pace)));
                // An inland fall comes down where the land either side drops
                // FALL_SIDE_DIP or more, FALL_SIDE_REACH blocks out as well as at
                // the banks, and FALL_INWARD blocks before that (the user,
                // 2026-12-10: where the land round a fall lay lower than the water
                // it made "a larger inverted v", "bring it inward by like 6 blocks
                // so it and the surrounding terrain are still similar in height").
                // Only the narrow banks counted, so the river ran on out over lower
                // land on a ridge of its own banks and fell at its end.
                // Falls into the sea too (the user, seed 0 at -4226 -6395: a river
                // on a tongue of its own level out to the cliff edge).
                if (fall && side[a] != null && target > lb) {
                    double d1 = Math.min(len, tn * len + ahead + FALL_INWARD);
                    int low = (int) Math.floor(Math.min(minProfile(prof[a], len, tj * len, d1), minProfile(side[a], len, tj * len, d1)));
                    // The whole fall comes down here (a part of it left a small step
                    // here and the rest at the old place).
                    if (low <= cur - FALL_SIDE_DIP) target = lb;
                }
                // A fall down to the sea's level: the ground beside it (base) does
                // not have the cliff the coast cuts in front of it yet, so it held
                // the river at its level to the end of the edge, out on a tongue of
                // its own banks past the cliff line (the user, seed 0 at -4226
                // -6395: "one we need to see being brought several blocks back").
                // It comes down SEA_FALL_BACK blocks before its last place.
                if (fall && lb == 0 && target > lb && tj * len >= t1 * len - SEA_FALL_BACK) target = lb;
                // A drop to the sea's level onto land (wide): all of it where the
                // ground SEA_FALL_REACH out on either side lies SEA_FALL_DIP below
                // the water. Only the narrow banks counted before, and Coast's
                // raised cliff strip and the river's own banks kept those at the
                // water's level to the very edge: the river ran out on a ridge
                // 8-15 blocks above the land beside it and dropped at its end
                // (the user, seed 2 at -2442 1001: "the river using a bridge to
                // reach the ocean"; "make the waterfall occur earlier"). Below
                // it the river is at the sea's level near its mouth, so the
                // rasterizer floods its carved valley (an inlet up to the fall)
                // and cuts the impact pool into it.
                if (wide[a] != null && target > lb) {
                    int far = (int) Math.floor(minProfile(wide[a], len, tj * len, Math.min(len, tn * len + ahead)));
                    if (far <= cur - SEA_FALL_DIP) target = lb;
                }
                if (STEP_DEBUG && target < cur - 1) {
                    double[] dp = new double[4];
                    curvePoint(a, tj, dp);
                    System.err.printf("edge %d at %.0f %.0f: j %d/%d tj %.2f len %.0f cur %d target %d bank %d side %s gentle %b plunge %b%n", a, dp[0], dp[1], j, npos, tj, len, cur, target, bank,
                        side[a] == null ? "-" : String.valueOf((int) Math.floor(minProfile(side[a], len, tj * len, Math.min(len, tn * len + ahead + FALL_INWARD)))), p.gentleSteps, plunge);
                }
                if (target < cur && p.gentleSteps && !plunge && cur - target >= 2 && cur - target <= SLOPE_MAX) {
                    // A drop of 2 .. SLOPE_MAX blocks becomes a slope: 1-block
                    // steps SLOPE_GAP blocks apart, the last one where the drop
                    // was and the others upstream of it (the user, 2026-11-27,
                    // seed -5173628293607829914 at -1205 2111: "such very small
                    // waterfalls dont look that good and make it hard to travel
                    // up the river ... turn all 5 block or under waterfalls into
                    // a slope"). Upstream is always safe, as for the 2-block
                    // split below: a lower level is held by banks that held the
                    // higher one. With less room since the step before, the gap
                    // shrinks to STEP_SPACING; steps that still do not fit stay
                    // together in the last one (a smaller fall: "when possible").
                    int d = cur - target;
                    double prevT = count[a] > 0 ? ts[size - 1] : t0 - SLOPE_SPACING / len;
                    double lo = Math.max(t0, prevT + SLOPE_SPACING / len);
                    double gap = Math.max(SLOPE_SPACING, Math.min(SLOPE_GAP, (tj - lo) * len / Math.max(1, d - 1)));
                    int ones = Math.min(d - 1, (int) Math.floor((tj - lo) * len / gap + 1e-9));   // 1-block steps before the last
                    // What does not fit upstream goes downstream, one block every
                    // SLOPE_GAP, as the 2-block split below does when it has no
                    // room upstream (the levee holds the stretch): up to the
                    // receiver's half width + 1 block short of node B, 0.9 at
                    // most. The banks often fall right where the step zone
                    // begins, which left the whole drop at its first candidate
                    // (the user: "I really think you do have space for these
                    // drops, just make them drop every 1-2 blocks").
                    // Where no other channel joins at B (a plain bend of one
                    // river), the receiver's half width need not be kept clear:
                    // on a wide river with nodes about its width apart it was
                    // the whole edge (seed -5173628293607829914 at -1162 2111: a
                    // 15-block edge, half width 7, room for one step only).
                    boolean chain = onlyDonor(a, b);
                    double tAfterMax = flow.isOcean(b) ? tj
                        : Math.max(t1, Math.min(0.9, 1.0 - ((chain ? 1.0 : halfWidth[b]) + 1.0) / len));
                    int down = Math.min(d - 1 - ones, Math.max(0, (int) Math.floor((tAfterMax - tj) * len / SLOPE_GAP + 1e-9)));
                    int need = size + Math.max(0, ones) + Math.max(0, down) + 1;   // (ones < 0 where nothing fits upstream: it overran by one)
                    if (need > ts.length) {
                        ts = java.util.Arrays.copyOf(ts, 2 * need);
                        lv = java.util.Arrays.copyOf(lv, 2 * need);
                    }
                    for (int m = ones; m >= 1; m--) {
                        ts[size] = (float) (tj - m * gap / len);
                        lv[size++] = --cur;
                        count[a]++;
                    }
                    cur = target + down;                                       // the step here takes what is left
                    ts[size] = (float) tj;
                    lv[size++] = cur;
                    count[a]++;
                    for (int m = 1; m <= down; m++) {
                        ts[size] = (float) (tj + m * SLOPE_GAP / len);
                        lv[size++] = --cur;
                        count[a]++;
                    }
                    skipUntil = tj + down * SLOPE_GAP / len;
                    continue;
                }
                if (target < cur) {
                    // A 2-block step on a gentle edge (not a fall, dropping at most
                    // 1 in SPLIT_STEP_GRADE on average) becomes two 1-block steps:
                    // the first SPLIT_STEP_BACK blocks upstream, or as far as room
                    // allows after the step before (the user: "relatively flat
                    // rivers are getting tons of 2 block drops"; a boat going up
                    // one looks wrong). Always safe: a lower level upstream is held
                    // by banks that held the higher one.
                    if (cur - target == 2 && !fall && drop <= len / SPLIT_STEP_GRADE) {
                        double prevT = count[a] > 0 ? ts[size - 1] : t0 - STEP_SPACING / len;
                        double tMid = Math.max(prevT + STEP_SPACING / len, tj - SPLIT_STEP_BACK / len);
                        double tAfter = tj + SPLIT_STEP_AFTER / len;
                        // The second half may go a little past the zone's end (short
                        // edges and wide rivers leave a zone of one or two candidates:
                        // most 2-block steps on gentle edges were there): up to the
                        // receiver's half width + 1 block short of node B, 0.9 at most.
                        double tAfterMax = Math.max(t1, Math.min(0.9, 1.0 - (halfWidth[b] + 1.0) / len));
                        if (tMid >= t0 && tMid <= tj - STEP_SPACING / len) {
                            if (size == ts.length) {
                                ts = java.util.Arrays.copyOf(ts, size * 2);
                                lv = java.util.Arrays.copyOf(lv, size * 2);
                            }
                            ts[size] = (float) tMid;
                            lv[size++] = cur - 1;
                            count[a]++;
                            cur = cur - 1;
                        } else if (tAfter <= tAfterMax && !flow.isOcean(b)) {
                            // No room upstream (the step at the zone's first
                            // candidate, often on wide rivers): the first block here,
                            // the second SPLIT_STEP_AFTER blocks on; candidates up to
                            // there are passed over (the levee holds the stretch).
                            if (size + 1 >= ts.length) {
                                ts = java.util.Arrays.copyOf(ts, size * 2 + 2);
                                lv = java.util.Arrays.copyOf(lv, size * 2 + 2);
                            }
                            ts[size] = (float) tj;
                            lv[size++] = cur - 1;
                            ts[size] = (float) tAfter;
                            lv[size++] = target;
                            count[a] += 2;
                            cur = target;
                            skipUntil = tAfter;
                            continue;
                        }
                    }
                    if (size == ts.length) {
                        ts = java.util.Arrays.copyOf(ts, size * 2);
                        lv = java.util.Arrays.copyOf(lv, size * 2);
                    }
                    ts[size] = (float) tj;
                    lv[size++] = target;
                    count[a]++;
                    cur = target;
                }
            }
        }
        return new Object[] {start, count, java.util.Arrays.copyOf(ts, size), java.util.Arrays.copyOf(lv, size)};
    }

    // ---------------------------------------------------------------------
    // Split channels: big rivers on very flat ground divide around an
    // island and join again soon after
    // ---------------------------------------------------------------------

    /**
     * A river splits only from this many times a creek's discharge
     * (widthDischarge: where creeks started until creeks began at half of it,
     * 2026-11-19), as the user asked ("10x bigger than a creek"): by the
     * width law that is about 2.6 times a creek's width, 6 blocks.
     */
    static final double SPLIT_MIN_RATIO = 10.0;
    /**
     * Chance that a split is tried at a node where one could start. Most
     * tries fail a test below (SplitDiag: about 1 in 8 is made), so on a flat
     * floodplain this splits the river every few hundred blocks. (0.3 until
     * the user asked for splits wherever there is flat land with room.)
     * 0.03 since 2026-12-17 (user: "make splits and oxbows twice as rare"):
     * 462 split channels against 914 at 0.5, seeds 0 and 2026, 3 x 3 regions.
     * Most tries at 0.5 fell on reaches another split then took, so the count
     * falls far slower than the chance (0.25: 786, 0.1: 591, 0.06: 526).
     */
    static final double SPLIT_CHANCE = 0.03;
    /**
     * Flat: the natural ground (filled surface) along the reach falls at most
     * this much per block (2.5 %, a block per 40). The reach may step down
     * (the side channel then steps down beside it). History: 0.4 % (what
     * computePositions calls fully flat: almost no reach passed), then 1.2 %
     * at one still level for the whole split, which inland rivers rarely
     * keep for long: of the reaches tried inland, two thirds were too short.
     */
    static final double SPLIT_MAX_GRADE = 0.025;
    /**
     * Flat ground with room (the user: splits "anywhere flat with enough
     * space, not only at sea level"): along the side channel the natural
     * ground lies at most SPLIT_MAX_RISE above the river's own banks (the
     * median natural ground beside the reach) and varies by at most
     * SPLIT_MAX_RELIEF (blocks, at vertical scale 1). At first the ground had
     * to be within 3 blocks of the WATER, which only low coastal plains
     * passed: 9 of 10 splits were within 4 blocks of sea level, while inland
     * rivers on flat land usually lie a few blocks below their banks.
     */
    static final double SPLIT_MAX_RISE = 3.0, SPLIT_MAX_RELIEF = 4.0;
    /** Dry land at least this wide (blocks) between the two channels where they run apart. */
    static final double SPLIT_ISLAND_MIN = 4.0;
    /** ... and at least this much (blocks) where either channel steps down (see sideFits). */
    static final double STEP_LAND = 1.5;
    /** Land the side channel keeps (blocks) from every other river and from lake water. */
    static final double SPLIT_CLEARANCE = 8.0;
    /**
     * Target length of a split (blocks): SPLIT_LEN_W plus up to
     * SPLIT_LEN_VAR_W river widths, at least SPLIT_LEN_MIN; no upper limit
     * (the user: "without a max size"; it was 400 blocks). 40 % shorter since
     * 2026-11-19 (the user: "make the island in between 40% shorter"; was 6,
     * 6 and 48); the island keeps its width (SPLIT_ISLAND_SHARE), so it is
     * shorter, not just smaller.
     */
    static final double SPLIT_LEN_W = 6, SPLIT_LEN_VAR_W = 6, SPLIT_LEN_MIN = 48;   // back to the first lengths (the user, 2026-12-06: "i'm not seeing any split islands, I bet they are joining back too fast"; were 2.16, 2.16, 17.4 after two cuts of 40 %). Longer reaches fold less: 662 splits instead of 444 (SplitDiag, -7050251568275389774, 3 x 3 regions)
    /**
     * The island's width where the channels are furthest apart: this share of
     * the reach's length plus up to SPLIT_ISLAND_VAR more. Kept at the share of
     * the first shortening (0.10 and 0.12 before it): keeping the old width as
     * well on reaches this short made side channels bend too sharply, and 96 %
     * of the tries failed (88 splits instead of 252 on 2026, 3 x 3 regions).
     */
    static final double SPLIT_ISLAND_SHARE = 0.167, SPLIT_ISLAND_VAR = 0.2;
    /**
     * Land (blocks) a side channel keeps from its own river's course above A
     * and below B, instead of SPLIT_CLEARANCE (the user, 2026-12-07: "still
     * not seeing splits in big rivers (like, 200+ creeks)"). Rivers 12+ wide
     * made 20 splits of 806 reaches tried (SplitDiag2, -1244477812907697794,
     * 3 x 3 regions): their side channels failed mostly by coming within 8
     * blocks plus the river's width of the same river's meanders just above
     * A or below B (about 1,050 of 1,420 "other rivers" failures; streams
     * joining the reach only about 210).
     */
    static final double STEM_CLEARANCE = 3.0;
    /** Edges up the main stem from A, and down from B, that count as the river's own course. */
    static final int STEM_UP = 6, STEM_DOWN = 12;

    /** True if edge e is the river's own course: up the main stem from a (STEM_UP edges), or down from b (STEM_DOWN). */
    private boolean ownCourse(int e, int a, int b) {
        for (int q = b, i = 0; q >= 0 && i <= STEM_DOWN; q = flow.receiver[q], i++) if (q == e) return true;
        for (int q = a, i = 0; q >= 0 && i <= STEM_UP; q = mainDonor[q], i++) if (q == e) return true;
        return false;
    }

    /**
     * Share of the discharge the side channel takes, drawn between these; the
     * original channel keeps the rest, always the larger part (the user,
     * 2026-11-19; was 0.2 .. 0.8).
     */
    static final double SPLIT_SHARE_MIN = 0.1, SPLIT_SHARE_MAX = 0.45;    // 0.1 since 2026-11-19 (user; was 0.2)
    /**
     * Inside a split only streams smaller than this share of the river at A
     * may join (they join the original channel; the side channel keeps clear
     * of them, as of every river); a bigger one ends the reach.
     */
    static final double SPLIT_JOIN_MAX = 0.3;
    /** Side channels never turn more than this between polyline segments (cosine of 30 degrees). */
    static final double SIDE_MAX_TURN_COS = 0.866;
    /** A side channel is stored as pieces of at most this many segments, each one Edge for the rasterizer. */
    static final int SIDE_PIECE_SEGS = 12;

    /** A side channel accepted by computeSplits, before packSplits cuts it into pieces. */
    private record SideChannel(double[] course, double[] hw, int[] level, int[] stepAt, int[] stepLevel, int up, int down, int a, int b,
                               double gm) {}

    /** Split reaches and their side channels (see computeSplits). Immutable. */
    private static final class Splits {
        /** Per node: width factor of the edge leaving it, 0 = the whole river; null if there are no splits. */
        final float[] branchScale;
        /**
         * Side channel pieces: points start[s] .. start[s] + count[s] - 1 of
         * x / z (blocks from the grid origin), t = share of the piece's length
         * up to each point; half widths wa, wb at its ends; still levels
         * levelA, levelB at its ends; stepT = share of its length where it
         * steps down from levelA to levelB, at (apexX, apexZ), or -1 for a
         * piece at one level (a piece has at most one step); the nodes where
         * its channel leaves and rejoins the river.
         */
        final int pieces;
        final int[] start, count, level, levelB, nodeA, nodeB;
        final float[] x, z, t, len, wa, wb, stepT, apexX, apexZ;
        /** Per piece: minX, minZ, maxX, maxZ of its points. */
        final float[] box;
        /** Nodes whose cell lies within a piece's box plus its half width and a margin: only there do point queries look at pieces. */
        final java.util.BitSet near;
        /** Number of side channels (of splits; oxbow lakes not counted). */
        final int channels;
        /** Number of oxbow lakes: channels channels .. channels + oxbows - 1 (see computeOxbows). */
        final int oxbows;
        /** Per piece: the channel it belongs to (side channels first, then oxbow lakes). */
        final int[] channel;
        /** Counters (see SPLIT_TRIED, OXBOW_TRIED). */
        final int[] stats, oxStats;

        Splits(float[] branchScale, int channels, int oxbows, int[] channel, int pieces, int[] start, int[] count, int[] level, int[] levelB,
               int[] nodeA, int[] nodeB, float[] x, float[] z, float[] t, float[] len, float[] wa, float[] wb, float[] stepT,
               float[] apexX, float[] apexZ, float[] box, java.util.BitSet near, int[] stats, int[] oxStats) {
            this.branchScale = branchScale;
            this.channels = channels;
            this.oxbows = oxbows;
            this.channel = channel;
            this.oxStats = oxStats;
            this.pieces = pieces;
            this.start = start; this.count = count; this.level = level; this.levelB = levelB; this.nodeA = nodeA; this.nodeB = nodeB;
            this.x = x; this.z = z; this.t = t; this.len = len; this.wa = wa; this.wb = wb;
            this.stepT = stepT; this.apexX = apexX; this.apexZ = apexZ;
            this.box = box;
            this.near = near;
            this.stats = stats;
        }
    }

    /**
     * Where big rivers split. Rivers are walked from their sources down; a
     * split may start at node A (with chance SPLIT_CHANCE) if at least
     * SPLIT_MIN_RATIO creeks' worth of water flows there, outside lakes. From
     * A the reach follows the river down to node B, SPLIT_LEN_W to
     * SPLIT_LEN_W + SPLIT_LEN_VAR_W river widths long (at least SPLIT_LEN_MIN,
     * no upper limit), as long as it stays flat (SPLIT_MAX_GRADE) and no big
     * river joins it in between (SPLIT_JOIN_MAX; any may join at A or B). The
     * reach may step down: the side channel then steps down too, at the same
     * share of its length, and all steps must lie where the channels run
     * well apart (SPLIT_STEPS), so the water is at one level where they fork
     * and where they meet again.
     *
     * The side channel takes a random share of the water (SPLIT_SHARE_*);
     * each channel gets the width of its share by the same width law as all
     * rivers (share ^ widthExp), so the original channel becomes narrower
     * along the reach. The side channel leaves at A and rejoins at B,
     * bulging out to one side along the river's broad course (sideCourse),
     * fastest near A: the island between is blunt upstream and tapers
     * downstream, as river islands are. It is accepted only if (either side
     * tried, in hashed order):
     *   - the island between the channels is at least SPLIT_ISLAND_MIN wide
     *     where they run apart, and the side channel never crosses the river;
     *   - it keeps SPLIT_CLEARANCE of land from every other river (and other
     *     side channel) and from lake water, and two nodes from the sea;
     *   - the natural ground beside it is at or above the water (no banks
     *     need building up, as for every river; see capLevelsToTerrain), and
     *     along it flat (SPLIT_MAX_RELIEF) and at most SPLIT_MAX_RISE above
     *     the river's own banks (the same floodplain, not a hill);
     *   - the same holds for the banks of the original channel, now narrower.
     * The nodes of the reach, and two after B, take part in no other split.
     *
     * Rejected: splitting the node graph itself (a second receiver per node).
     * Every rule of the network (one receiver per node, levels never rising
     * downstream, flow accumulation) relies on the receiver forest. A side
     * channel at the reach's single still level needs none of that: it is
     * extra channel geometry, like the curves.
     */
    private Splits computeSplits(BaseHeight base) {
        int n = w * h;
        double minQ = SPLIT_MIN_RATIO * widthDischarge;
        long salt = seed ^ 0x53504C49L;
        double maxRise = SPLIT_MAX_RISE * Math.sqrt(Math.max(1.0, p.yScale));
        boolean[] used = new boolean[n];
        int[] stats = new int[3 * SPLIT_STATS];                                // coast (water 0-3 above the sea), inland, rivers 12+ wide
        float[] scale = null;
        java.util.ArrayList<SideChannel> sides = new java.util.ArrayList<>();
        java.util.ArrayList<double[]> courses = new java.util.ArrayList<>();   // the same, for the distance tests
        java.util.ArrayList<double[]> halfWidths = new java.util.ArrayList<>();
        int[] path = new int[64];
        double[] pt = new double[4];
        for (int q = flow.order.length - 1; q >= 0; q--) {                      // sources first
            int a = flow.order[q];
            if (used[a] || !hasEdge(a) || lakeId[a] >= 0 || flow.discharge[a] < minQ) continue;
            if (Hash.unit(Hash.of(salt, key(a))) >= SPLIT_CHANCE) continue;
            double full = 2.0 * halfWidth[a];
            double target = Math.max(SPLIT_LEN_MIN, (SPLIT_LEN_W + SPLIT_LEN_VAR_W * Hash.unit(Hash.of(salt, key(a), 1))) * full);
            double least = Math.max(0.75 * SPLIT_LEN_MIN, 1.44 * full);        // when the flat reach ends early
            // ---- the reach: down the river while it is flat (it may step down)
            int k = 0, c = a, lvl = level[a];
            double len = 0;
            path[0] = a;
            while (len < target) {
                if (k == path.length - 1) path = java.util.Arrays.copyOf(path, 2 * path.length);
                int r = flow.receiver[c];
                if (r < 0 || flow.isOcean(r) || lakeId[r] >= 0 || used[r] || !hasEdge(r)) break;
                if (k > 0 && riverJoins(c, path[k - 1], SPLIT_JOIN_MAX * flow.discharge[a])) break;   // c would lie inside the split
                if (flow.filled[c] - flow.filled[r] > SPLIT_MAX_GRADE * arcLen[c]) break;
                path[++k] = r;
                len += arcLen[c];
                c = r;
            }
            int so = (halfWidth[a] >= 6 ? 2 : lvl >= 4 ? 1 : 0) * SPLIT_STATS;   // counters: coast, inland, or rivers 12+ wide
            stats[so + SPLIT_TRIED]++;
            if (k == 0 || len < least) { stats[so + SPLIT_SHORT]++; continue; }
            // ---- the split; if a step of the river lies where the channels meet, or
            //      another river is in the way, again with the reach an edge shorter
            //      (which also moves its steps away from the fork, as a share of its
            //      length, and leaves out streams joining near its end)
            SideChannel made;
            int[] why = new int[1];
            while (true) {
                made = trySplit(a, path, k, len, lvl, salt, maxRise, base, courses, halfWidths, stats, so, why, pt);
                if (made != null || (why[0] != SPLIT_STEPS && why[0] != SPLIT_RIVERS) || k < 2 || len - arcLen[path[k - 1]] < least) break;
                len -= arcLen[path[--k]];
            }
            if (made == null) continue;
            stats[so + SPLIT_MADE]++;
            int b = path[k];
            // ---- accept
            if (scale == null) scale = new float[n];
            for (int i = 0; i < k; i++) scale[path[i]] = (float) made.gm();
            for (int i = 0; i <= k; i++) used[path[i]] = true;
            for (int i = 0, r = flow.receiver[b]; i < 2 && r >= 0 && !flow.isOcean(r); i++, r = flow.receiver[r]) used[r] = true;
            sides.add(made);
            courses.add(made.course());
            halfWidths.add(made.hw());
        }
        int splitChannels = sides.size();
        int[] oxStats = computeOxbows(base, used, scale, maxRise, sides, courses, halfWidths, pt);
        int oxbowChannels = sides.size() - splitChannels;
        computeDistributaries(base, used, scale, sides, courses, halfWidths);
        return packSplits(scale, sides, splitChannels, oxbowChannels, stats, oxStats);
    }

    /**
     * One try of computeSplits: splits the reach path[0 .. k] (len blocks,
     * starting at level lvl) or returns null, counting the failed tests in
     * stats (offset so) and leaving in why[0] SPLIT_STEPS if a side failed on
     * steps (computeSplits then tries a shorter reach), else the last failure.
     */
    private SideChannel trySplit(int a, int[] path, int k, double len, int lvl, long salt, double maxRise, BaseHeight base,
                                 java.util.List<double[]> courses, java.util.List<double[]> halfWidths, int[] stats, int so,
                                 int[] why, double[] pt) {
        why[0] = 0;
        int b = path[k];
        // ---- its steps: where along it (blocks from A) and the level after each
        int ns = 0;
        for (int i = 0; i < k; i++) ns += schedCount[path[i]];
        double[] stepPos = new double[ns];
        int[] stepLevel = new int[ns];
        double cum = 0;
        for (int i = 0, si = 0; i < k; i++) {
            int e = path[i];
            for (int j = 0; j < schedCount[e]; j++, si++) {
                stepPos[si] = cum + schedT[schedStart[e] + j] * arcLen[e];
                stepLevel[si] = schedLevel[schedStart[e] + j];
            }
            cum += arcLen[e];
        }
        double share = SPLIT_SHARE_MIN + (SPLIT_SHARE_MAX - SPLIT_SHARE_MIN) * Hash.unit(Hash.of(salt, key(a), 2));
        double gs = StrictMath.pow(share, p.widthExp), gm = StrictMath.pow(1.0 - share, p.widthExp);
        double hwA = halfWidth[a], hwEnd = halfWidth[path[k - 1]];
        // ---- the original channel, narrower: its banks must still hold the water.
        //      Also how high the natural ground beside the whole river lies above
        //      its water (its floodplain): the side channel's ground is measured
        //      against the median.
        double zoneA = hwA + 2.0, zoneB = halfWidth[b] + 2.0;
        boolean banksOk = true;
        java.util.ArrayList<Double> bankAbove = new java.util.ArrayList<>();
        for (int i = 0; i < k && banksOk; i++) {
            int e = path[i], r = path[i + 1];
            int m = Math.max(1, (int) Math.ceil(arcLen[e] / PROFILE_SPACING));
            for (int s = 0; s <= m && banksOk; s++) {
                double t = (double) s / m;
                curvePoint(e, t, pt);
                if (Math.hypot(pt[0] - px[a], pt[1] - pz[a]) < zoneA || Math.hypot(pt[0] - px[b], pt[1] - pz[b]) < zoneB) continue;
                int here = levelOnEdge(e, t);
                double hwFull = halfWidth[e] + (endWidth(e, r) - halfWidth[e]) * t;
                banksOk = banksHold(base, pt[0], pt[1], -pt[3], pt[2], hwFull * gm, here);
                double off = hwFull + BANK_FAR;
                bankAbove.add(base.at(pt[0] - pt[3] * off, pt[1] + pt[2] * off) - here);
                bankAbove.add(base.at(pt[0] + pt[3] * off, pt[1] - pt[2] * off) - here);
            }
        }
        if (!banksOk) { stats[so + SPLIT_MAIN_BANKS]++; why[0] = SPLIT_MAIN_BANKS; return null; }
        java.util.Collections.sort(bankAbove);
        double floodplain = bankAbove.isEmpty() ? 0 : Math.max(0, bankAbove.get(bankAbove.size() / 2));
        // ---- the side channel: try both sides
        int total = 1;
        for (int i = 0; i < k; i++) total += curveCount[path[i]] - 1;
        double[] mx = new double[total], mz = new double[total];
        int o = 0;
        for (int i = 0; i < k; i++) {
            int e = path[i], s0 = curveStart[e], cnt = curveCount[e];
            for (int j = i == 0 ? 0 : 1; j < cnt; j++) { mx[o] = curveX[s0 + j]; mz[o] = curveZ[s0 + j]; o++; }
        }
        double island = Math.max(SPLIT_ISLAND_MIN, (SPLIT_ISLAND_SHARE + SPLIT_ISLAND_VAR * Hash.unit(Hash.of(salt, key(a), 3))) * len);
        double kappa = 0.4 * Hash.unit(Hash.of(salt, key(a), 4)), phase = 2 * Math.PI * Hash.unit(Hash.of(salt, key(a), 5));
        int first = Hash.unit(Hash.of(salt, key(a), 6)) < 0.5 ? 1 : -1;
        // Both sides, and if both fold (the offset course bends tighter than
        // the river where it is far out), both again with a narrower island.
        SideChannel made = null;
        for (int shape = 0; shape < 2 && made == null; shape++) {
            if (shape == 1) {
                if (why[0] != SPLIT_FOLDS || island <= SPLIT_ISLAND_MIN) break;
                island = Math.max(SPLIT_ISLAND_MIN, 0.5 * island);
            }
            double d0 = (gm + gs) * 0.5 * (hwA + hwEnd) + island;
            for (int tries = 0; tries < 2 && made == null; tries++) {
                int side = tries == 0 ? first : -first;
                double[] cand = sideCourse(mx, mz, len, d0, side, kappa, phase);
                if (cand == null) { stats[so + SPLIT_FOLDS]++; if (why[0] != SPLIT_STEPS && why[0] != SPLIT_RIVERS) why[0] = SPLIT_FOLDS; continue; }
                int m = cand.length / 2 - 1;
                double hs = hwA * gs;                                           // its share of the water at A; streams joining inside go to the other channel
                double[] hw = new double[m + 1];
                java.util.Arrays.fill(hw, hs);
                // Its own steps (placed by sideFits) each need room before (as at
                // a node: the step's V reaches back a half width) and after (the
                // flowing water below a step, shortened to fit, Edge.lastReach).
                double seg = 0;
                for (int j = 1; j <= m; j++) seg += Math.hypot(cand[2 * j] - cand[2 * j - 2], cand[2 * j + 1] - cand[2 * j - 1]);
                seg /= m;
                int up = (int) Math.ceil((2 * hs + 3) / seg), down = (int) Math.ceil((hs + 6) / seg);
                int[] stepAt = new int[ns], lv = new int[m + 1];
                int fail = sideFits(cand, hw, lv, stepAt, stepPos, stepLevel, lvl, len, up, down, d0, kappa, phase, mx, mz, gm,
                    hwA, hwEnd, path, k, floodplain, maxRise, base, courses, halfWidths);
                if (fail == 0) made = new SideChannel(cand, hw, lv, stepAt, stepLevel, up, down, a, b, gm);
                else {
                    stats[so + fail]++;
                    if (why[0] != SPLIT_STEPS && why[0] != SPLIT_RIVERS) why[0] = fail;   // (worth a shorter try)
                }
            }
        }
        return made;
    }

    /** Still level of the edge leaving e at share t of its length, by its step schedule (the steps' apexes, not their exact V shape). */
    private int levelOnEdge(int e, double t) {
        int lv = level[e];
        for (int j = 0; j < schedCount[e]; j++) {
            if (t < schedT[schedStart[e] + j]) break;
            lv = schedLevel[schedStart[e] + j];
        }
        return lv;
    }

    /**
     * Counters of computeSplits, for tools (splitStats): reaches tried, too
     * short, original channel's banks too low, and per side tried the test
     * that failed (SPLIT_SEA .. SPLIT_FOLDS); splits made. splitStats holds
     * them twice: for water 0-3 blocks above sea level, then for higher water
     * (index + SPLIT_STATS).
     */
    public static final int SPLIT_TRIED = 0, SPLIT_SHORT = 1, SPLIT_MAIN_BANKS = 2, SPLIT_SEA = 3, SPLIT_LAKE = 4,
        SPLIT_ISLAND = 5, SPLIT_BANKS = 6, SPLIT_RISE = 7, SPLIT_RIVERS = 8, SPLIT_SIDES = 9, SPLIT_FOLDS = 10,
        SPLIT_STEPS = 11, SPLIT_MADE = 12, SPLIT_STATS = 13;

    /** The counters of computeSplits (see SPLIT_TRIED); a copy. */
    public int[] splitStats() {
        return splits.stats.clone();
    }

    /** True if a river other than prev, with at least discharge q, flows into node c. */
    private boolean riverJoins(int c, int prev, double q) {
        int ci = c % w, cj = c / w;
        for (int k = 0; k < 8; k++) {
            int ni = ci + FlowRouter.DX[k], nj = cj + FlowRouter.DZ[k];
            if (ni < 0 || nj < 0 || ni >= w || nj >= h) continue;
            int d = nj * w + ni;
            if (d != prev && flow.receiver[d] == c && halfWidth[d] > 0 && flow.discharge[d] >= q) return true;
        }
        return false;
    }

    /** True if the natural ground beside a channel of half width hw at (x, z), across direction (nx, nz), is at or above level lvl on both sides. */
    private static boolean banksHold(BaseHeight base, double x, double z, double nx, double nz, double hw, int lvl) {
        for (int s = 0; s < 2; s++) {
            double off = hw + (s == 0 ? BANK_NEAR : BANK_FAR);
            if (base.at(x + nx * off, z + nz * off) < lvl || base.at(x - nx * off, z - nz * off) < lvl) return false;
        }
        return true;
    }

    /** Sideways offset of a side channel at share u of its length, as a share of d0 (see sideCourse). */
    private static double sideBump(double u, double kappa, double phase) {
        double warped = u + kappa * u * (1.0 - u);                        // the widest point moves upstream
        return StrictMath.sin(Math.PI * warped) * (1.0 + 0.15 * StrictMath.sin(3.0 * Math.PI * u + phase));
    }

    /**
     * Centre line of a side channel along the main course (points mx, mz from
     * vertex A to vertex B, len blocks long): points every CURVE_STEP blocks
     * or so, as x0, z0, x1, z1, ..., from A to B exactly. The course is first
     * smoothed (a binomial filter, about 0.15 of its length wide, ends fixed),
     * so the side channel follows the river's broad course, not its small
     * meanders, then moved sideways (side = +1 or -1) by d0 * sideBump(u): 0
     * at both ends, widest towards the upstream end (kappa 0 .. 0.4 moves it
     * from the middle to about 0.43 of the length), with a gentle wobble;
     * plus wherever the river bends out towards that side, as far as it does.
     * Null where the result would turn more than 30 degrees between segments
     * (an offset curve folds where the course bends tighter than the offset).
     */
    private static double[] sideCourse(double[] mx, double[] mz, double len, double d0, int side, double kappa, double phase) {
        int m = Math.max(8, (int) Math.ceil(len / CURVE_STEP));
        int np = mx.length;
        double[] cum = new double[np];
        for (int i = 1; i < np; i++) cum[i] = cum[i - 1] + Math.hypot(mx[i] - mx[i - 1], mz[i] - mz[i - 1]);
        double total = cum[np - 1];
        double[] rx = new double[m + 1], rz = new double[m + 1];
        int seg = 0;
        for (int j = 0; j <= m; j++) {
            double s = total * j / m;
            while (seg < np - 2 && cum[seg + 1] < s) seg++;
            double f = cum[seg + 1] > cum[seg] ? (s - cum[seg]) / (cum[seg + 1] - cum[seg]) : 0;
            f = f < 0 ? 0 : (f > 1 ? 1 : f);
            rx[j] = mx[seg] + (mx[seg + 1] - mx[seg]) * f;
            rz[j] = mz[seg] + (mz[seg + 1] - mz[seg]) * f;
        }
        int iters = Math.max(1, Math.min(400, (int) Math.round(0.045 * m * m)));
        double[] sx = rx.clone(), sz = rz.clone(), tx = new double[m + 1], tz = new double[m + 1];
        for (int it = 0; it < iters; it++) {
            System.arraycopy(sx, 0, tx, 0, m + 1);
            System.arraycopy(sz, 0, tz, 0, m + 1);
            for (int j = 1; j < m; j++) {
                sx[j] = 0.25 * tx[j - 1] + 0.5 * tx[j] + 0.25 * tx[j + 1];
                sz[j] = 0.25 * tz[j - 1] + 0.5 * tz[j] + 0.25 * tz[j + 1];
            }
        }
        // Where the river itself bends out towards the side channel (beyond the
        // smoothed course), the side channel moves out as far: the island keeps
        // its width; elsewhere the side channel stays smooth.
        double[] out = new double[2 * (m + 1)];
        for (int j = 0; j <= m; j++) {
            int j0 = Math.max(0, j - 1), j1 = Math.min(m, j + 1);
            double dx = sx[j1] - sx[j0], dz = sz[j1] - sz[j0], dl = Math.max(1e-9, Math.hypot(dx, dz));
            double nx = -dz / dl, nz = dx / dl;
            double towards = side * ((rx[j] - sx[j]) * nx + (rz[j] - sz[j]) * nz);
            double off = side * (d0 * sideBump((double) j / m, kappa, phase) + Math.max(0, towards));
            out[2 * j] = sx[j] + nx * off;
            out[2 * j + 1] = sz[j] + nz * off;
        }
        out[0] = mx[0];
        out[1] = mz[0];
        out[2 * m] = mx[np - 1];
        out[2 * m + 1] = mz[np - 1];
        for (int j = 1; j < m; j++) {
            double ax = out[2 * j] - out[2 * j - 2], az = out[2 * j + 1] - out[2 * j - 1];
            double bx = out[2 * j + 2] - out[2 * j], bz = out[2 * j + 3] - out[2 * j + 1];
            double cos = (ax * bx + az * bz) / Math.max(1e-9, Math.hypot(ax, az) * Math.hypot(bx, bz));
            if (cos < SIDE_MAX_TURN_COS) return null;
        }
        return out;
    }

    /** Distance (blocks) from (x, z) to the polyline through xs, zs. */
    private static double polylineDistance(double[] xs, double[] zs, double x, double z) {
        double best = Double.MAX_VALUE;
        for (int i = 0; i + 1 < xs.length; i++) {
            double x0 = xs[i], z0 = zs[i], dx = xs[i + 1] - x0, dz = zs[i + 1] - z0, l2 = dx * dx + dz * dz;
            double f = l2 > 0 ? ((x - x0) * dx + (z - z0) * dz) / l2 : 0;
            f = f < 0 ? 0 : (f > 1 ? 1 : f);
            double ex = x - (x0 + dx * f), ez = z - (z0 + dz * f);
            best = Math.min(best, ex * ex + ez * ez);
        }
        return Math.sqrt(best);
    }

    /** The point s blocks along the polyline xs, zs (cum: arc length up to each point) into out[0], out[1]. */
    private static void pointAlong(double[] xs, double[] zs, double[] cum, double s, double[] out) {
        int i = 0;
        while (i < xs.length - 2 && cum[i + 1] < s) i++;
        double f = cum[i + 1] > cum[i] ? (s - cum[i]) / (cum[i + 1] - cum[i]) : 0;
        f = f < 0 ? 0 : (f > 1 ? 1 : f);
        out[0] = xs[i] + (xs[i + 1] - xs[i]) * f;
        out[1] = zs[i] + (zs[i + 1] - zs[i]) * f;
    }

    /** As polylineDistance, for a polyline stored as x0, z0, x1, z1, ... */
    private static double courseDistance(double[] c, double x, double z) {
        double best = Double.MAX_VALUE;
        for (int i = 0; i + 3 < c.length; i += 2) {
            double x0 = c[i], z0 = c[i + 1], dx = c[i + 2] - x0, dz = c[i + 3] - z0, l2 = dx * dx + dz * dz;
            double f = l2 > 0 ? ((x - x0) * dx + (z - z0) * dz) / l2 : 0;
            f = f < 0 ? 0 : (f > 1 ? 1 : f);
            double ex = x - (x0 + dx * f), ez = z - (z0 + dz * f);
            best = Math.min(best, ex * ex + ez * ez);
        }
        return Math.sqrt(best);
    }

    /**
     * The tests of computeSplits for one side channel course (points c, half
     * widths hw): island width, the sea, lakes, steps, banks and floodplain,
     * other rivers and side channels. path[0 .. k] is the reach (A .. B),
     * starting at level lvl, with steps at stepPos (blocks from A along the
     * river) down to stepLevel. Places the side channel's own steps (into
     * stepAt, each needing up points of room before it and down after) and
     * fills lv, its still level at each point. Returns 0 if all pass, else the
     * failed test (SPLIT_SEA .. SPLIT_STEPS).
     */
    private int sideFits(double[] c, double[] hw, int[] lv, int[] stepAt, double[] stepPos, int[] stepLevel, int lvl, double len,
                         int up, int down, double d0, double kappa, double phase, double[] mx, double[] mz, double gm,
                         double hwA, double hwEnd, int[] path, int k, double floodplain, double maxRise, BaseHeight base,
                         java.util.List<double[]> courses, java.util.List<double[]> halfWidths) {
        int m = c.length / 2 - 1, a = path[0], b = path[k];
        double ax = px[a], az = pz[a], bx = px[b], bz = pz[b];
        double[] land = new double[m + 1];                                    // land between the channels at each point
        double x0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, z0 = Double.MAX_VALUE, z1 = -Double.MAX_VALUE, hwMax = 0;
        for (int j = 0; j <= m; j++) {
            double x = c[2 * j], z = c[2 * j + 1];
            x0 = Math.min(x0, x); x1 = Math.max(x1, x); z0 = Math.min(z0, z); z1 = Math.max(z1, z);
            hwMax = Math.max(hwMax, hw[j]);
            // The sea: no sea node within the channel's half width plus SPLIT_CLEARANCE,
            // and at least the neighbouring nodes (a sea node's cell holds the coast
            // somewhere). Two whole nodes, as first, kept wide rivers near the coast
            // from splitting at all.
            int ring = 1 + (int) ((hw[j] + SPLIT_CLEARANCE) / cellSize);
            int ni = (int) Math.floor(x / cellSize), nj = (int) Math.floor(z / cellSize);
            if (ni < ring || nj < ring || ni >= w - ring || nj >= h - ring) return SPLIT_SEA;
            for (int dj = -ring; dj <= ring; dj++) for (int di = -ring; di <= ring; di++) if (flow.isOcean((nj + dj) * w + ni + di)) return SPLIT_SEA;
            // Lake water.
            if (lakeWaterDistance(x, z) < hw[j] + SPLIT_CLEARANCE) return SPLIT_LAKE;
            // The island: where the channels run apart, at least SPLIT_ISLAND_MIN of land
            // between them; nearer the ends the side channel at least never crosses the river.
            if (j == 0 || j == m) continue;                                   // A and B themselves
            double hwM = (hwA + (hwEnd - hwA) * j / m) * gm;
            double apart = hwM + hw[j] + SPLIT_ISLAND_MIN, off = d0 * Math.abs(sideBump((double) j / m, kappa, phase));
            double dMain = polylineDistance(mx, mz, x, z);
            if (off >= apart ? dMain < apart : dMain < 0.5 * off) return SPLIT_ISLAND;
            land[j] = dMain - hwM - hw[j];
        }
        // Steps only where land lies between the two channels (STEP_LAND), so
        // that where their water meets (near the fork and the junction) it is at
        // one level. The river's own steps, from a little before each (as at a
        // node) to past its flowing water:
        int ns = stepPos.length;
        double[] cum = new double[mx.length];
        for (int i = 1; i < mx.length; i++) cum[i] = cum[i - 1] + Math.hypot(mx[i] - mx[i - 1], mz[i] - mz[i - 1]);
        double[] pt = new double[2];
        for (int i = 0; i < ns; i++) {
            double hwM = (hwA + (hwEnd - hwA) * stepPos[i] / len) * gm;
            for (double s = stepPos[i] - (2 * hwM + 3); s <= stepPos[i] + hwM + 11; s += 2) {
                pointAlong(mx, mz, cum, Math.max(0, Math.min(cum[cum.length - 1], s)), pt);
                if (courseDistance(c, pt[0], pt[1]) - hwM - hw[0] < STEP_LAND) return SPLIT_STEPS;
            }
        }
        // ... and the side channel's: at the same share of its length, moved into
        // the longest stretch with land between, each with its room, in order.
        int lo = -1, hi = -1;
        for (int j = 1, runStart = -1; j <= m; j++) {
            boolean ok = j < m && land[j] >= STEP_LAND;
            if (ok && runStart < 0) runStart = j;
            if (!ok && runStart >= 0) {
                if (j - 1 - runStart > hi - lo) { lo = runStart; hi = j - 1; }
                runStart = -1;
            }
        }
        for (int i = 0, prev = Integer.MIN_VALUE / 2; i < ns; i++) {
            if (lo < 0) return SPLIT_STEPS;
            int j = (int) Math.round(stepPos[i] / len * m);
            j = Math.max(j, Math.max(lo + up, prev + up + down));
            if (j > hi - down) return SPLIT_STEPS;
            stepAt[i] = prev = j;
        }
        for (int j = 0, si = 0, cur = lvl; j <= m; j++) {
            while (si < ns && j > stepAt[si]) cur = stepLevel[si++];
            lv[j] = cur;
        }
        // Ends: within these radii of A and B the channels (and the rivers joining there) meet.
        double endA = 1.6 * halfWidth[a] + hw[0] + SPLIT_CLEARANCE, endB = 1.6 * halfWidth[b] + hw[m] + SPLIT_CLEARANCE;
        double groundLow = Double.MAX_VALUE, groundHigh = -Double.MAX_VALUE;
        for (int j = 1; j < m; j++) {
            double x = c[2 * j], z = c[2 * j + 1];
            if (Math.hypot(x - ax, z - az) < endA || Math.hypot(x - bx, z - bz) < endB) continue;
            // Banks, and flat ground no higher above the water than the river's own
            // banks are (floodplain: how high those lie above the river's water).
            double dx = c[2 * j + 2] - c[2 * j - 2], dz = c[2 * j + 3] - c[2 * j - 1], dl = Math.max(1e-9, Math.hypot(dx, dz));
            if (!banksHold(base, x, z, -dz / dl, dx / dl, hw[j], lv[j])) return SPLIT_BANKS;
            double g = base.at(x, z) - lv[j];
            if (g > floodplain + maxRise) return SPLIT_RISE;
            groundLow = Math.min(groundLow, g);
            groundHigh = Math.max(groundHigh, g);
        }
        if (groundHigh - groundLow > SPLIT_MAX_RELIEF * maxRise / SPLIT_MAX_RISE) return SPLIT_RISE;   // (scaled like maxRise)
        // Other rivers: all but the reach itself and, near A and B, the rivers meeting there.
        double pad = 1.6 * maxHalfWidth + hwMax + SPLIT_CLEARANCE + 2 * cellSize;
        int i0 = Math.max(0, (int) Math.floor((x0 - pad) / cellSize)), i1 = Math.min(w - 1, (int) Math.floor((x1 + pad) / cellSize));
        int j0 = Math.max(0, (int) Math.floor((z0 - pad) / cellSize)), j1 = Math.min(h - 1, (int) Math.floor((z1 + pad) / cellSize));
        for (int nj = j0; nj <= j1; nj++) {
            for (int ni = i0; ni <= i1; ni++) {
                int e = nj * w + ni;
                if (!hasEdge(e)) continue;
                boolean onReach = false;
                for (int i = 0; i < k && !onReach; i++) onReach = path[i] == e;
                if (onReach) continue;
                int r = flow.receiver[e];
                boolean atA = r == a, atB = r == b || e == b;             // arriving at A or B, or leaving B
                // Its widest: a mouth widens to 1.6 half widths, a tributary to 1.15.
                double clear = (flow.isOcean(r) ? 1.6 : 1.15) * Math.max(halfWidth[e], halfWidth[r]) + SPLIT_CLEARANCE;
                int stem = -1;                                            // whether e is the river's own course (ownCourse), asked when needed
                for (int j = 0; j <= m; j++) {
                    double x = c[2 * j], z = c[2 * j + 1];
                    if (atA && Math.hypot(x - ax, z - az) < endA) continue;
                    if (atB && Math.hypot(x - bx, z - bz) < endB) continue;
                    double d = centreLineDistance(e, x, z);
                    if (d < clear + hw[j]) {
                        if (stem < 0) stem = ownCourse(e, a, b) ? 1 : 0;
                        if (stem == 1 && d >= clear - SPLIT_CLEARANCE + STEM_CLEARANCE + hw[j]) continue;
                        return SPLIT_RIVERS;
                    }
                }
            }
        }
        // Side channels placed before.
        for (int s = 0; s < courses.size(); s++) {
            double[] o = courses.get(s), ow = halfWidths.get(s);
            double owMax = 0;
            for (double v : ow) owMax = Math.max(owMax, v);
            for (int j = 0; j <= m; j++) {
                if (courseDistance(o, c[2 * j], c[2 * j + 1]) < owMax + hw[j] + SPLIT_CLEARANCE) return SPLIT_SIDES;
            }
        }
        return 0;
    }

    // ---------------------------------------------------------------------
    // Oxbow lakes: meander loops a river has cut off, left beside it as a
    // crescent of still water on its flat floodplain
    // ---------------------------------------------------------------------

    /**
     * Oxbow lakes lie beside rivers from this many creeks' worth of water
     * (widthDischarge; by the width law about twice a creek's width). Less
     * than a split needs (SPLIT_MIN_RATIO): any river meandering freely over
     * a floodplain cuts off loops, while dividing round islands takes a big one.
     */
    static final double OXBOW_MIN_RATIO = 5.0;
    /**
     * Chance that an oxbow is tried at a node where one could lie (flat,
     * big enough, not on a split). Calibrated so that there is about one
     * oxbow lake per four splits (SplitDiag, 3 x 3 regions of seeds 0 and
     * 2026). The user: "proportionally rare as they are in real life compared
     * to splits". There is no measured ratio to copy (both are common on
     * lowland rivers, oxbows on single meandering channels, islands on big
     * or braided ones); one in four keeps oxbows a find, not a pattern.
     * At 0.1, 40 % of the tries made a lake: 147 and 217 lakes against 46
     * and 134 splits. 0.0125 until the loops grew 50 % (OXBOW_RADIUS_*):
     * larger loops fail more often (26 lakes instead of 36 on both seeds),
     * so the chance went up to keep the count.
     * 0.13 since 2026-12-17 (user: "make them occur 1/3 as often as river
     * splits"): 106 + 192 lakes against 381 + 533 splits (0.33), seeds 0 and
     * 2026, 3 x 3 regions; at 0.0175 it had fallen to 0.05 per split as
     * splits grew longer and more common. 0.047 since the same day (user:
     * "make splits and oxbows twice as rare", with SPLIT_CHANCE): 156 lakes
     * against 298, still one per three splits.
     */
    static final double OXBOW_CHANCE = 0.047;
    /**
     * Radius of the loop's centre line, in river widths. Meander bends mostly
     * curve at 2-3 channel widths, and a loop is cut off where it has closed
     * on itself, so the lake keeps that curve; that was the first version.
     * 50 % larger since 2026-11-21 (the user: "a little bigger, not in
     * width, but in size, like, 50% bigger"): the lake keeps its width
     * (OXBOW_WIDTH_*) and gets 50 % longer and wider across, a loop of a
     * bend that had grown past the usual before it was cut off.
     */
    static final double OXBOW_RADIUS_MIN = 3.0, OXBOW_RADIUS_MAX = 4.5;
    /**
     * Half width of the lake as a share of the river's: the cut-off loop
     * keeps the channel's width, then silts up and narrows.
     */
    static final double OXBOW_WIDTH_MIN = 0.6, OXBOW_WIDTH_MAX = 0.9, OXBOW_HW_MIN = 1.5;
    /**
     * Half the angle of the gap facing the river (radians, 35-60 degrees):
     * the old neck, where the river broke through. The lake is the rest of the
     * loop, 240-290 degrees of arc, a crescent with its horns towards the river.
     */
    static final double OXBOW_GAP_MIN = Math.toRadians(35), OXBOW_GAP_MAX = Math.toRadians(60);
    /**
     * Land between the horns' water and the river's (blocks): the silt plug
     * that sealed the loop off, and the river's bank. Drawn between these;
     * where the river beside the horn lies at another level, 2 blocks more
     * per block of difference (oxbowFits).
     */
    static final double OXBOW_PLUG_MIN = 3.0, OXBOW_PLUG_MAX = 8.0;
    /** The horns narrow to this share of the lake's half width, over the outer OXBOW_TAPER of its length at each end (silted). */
    static final double OXBOW_HORN = 0.45, OXBOW_TAPER = 0.3;
    /**
     * Shape: up to OXBOW_ELONG longer across the river than along it, or the
     * other way; leaning downstream by up to OXBOW_LEAN (radians, as meander
     * loops migrate down the valley); the radius wobbling by OXBOW_WOBBLE.
     */
    static final double OXBOW_ELONG = 0.2, OXBOW_LEAN = 0.35, OXBOW_WOBBLE = 0.08;
    /** Points along the lake's centre line every this many blocks or so. */
    static final double OXBOW_SEG = 3.0;
    /** Land inside the loop (the old point bar), at least this wide from the water to the loop's centre (blocks). */
    static final double OXBOW_ISLAND_MIN = 4.0;
    /** A river is the one the loop was cut off from (only the plug between) if it carries this share of the water at the oxbow's node. */
    static final double OXBOW_MAIN_SHARE = 0.5;
    /** Counters of computeOxbows (oxbowStats): nodes tried, too steep, then per side tried the test that failed; lakes made. */
    public static final int OXBOW_TRIED = 0, OXBOW_STEEP = 1, OXBOW_SEA = 2, OXBOW_LAKE = 3, OXBOW_BANKS = 4, OXBOW_RISE = 5,
        OXBOW_RIVERS = 6, OXBOW_SIDES = 7, OXBOW_MADE = 8, OXBOW_STATS = 9;

    /**
     * Oxbow lakes. Rivers are walked from their sources down; at a node of a
     * river of OXBOW_MIN_RATIO creeks or more, outside lakes and splits, with
     * chance OXBOW_CHANCE, an oxbow is tried beside the middle of the edge
     * leaving it, if that edge is flat (SPLIT_MAX_GRADE): a crescent (see
     * oxbowCourse) on one side of the river, its horns OXBOW_PLUG_* from it,
     * or on the other side. Accepted if it keeps clear of the sea, lakes,
     * other rivers and side channels, and lies on the same floodplain as the
     * river (the tests of a side channel, see oxbowFits). Its water is the
     * river's still level at that node: the ground water a cut-off loop
     * keeps. Added to sides as a side channel joining nothing (a = b = the
     * node; no steps), so the rasterizer shapes its water, bed, banks and
     * valley like a side channel's, with round ends at the horns.
     *
     * Rejected: a lake in a hollow (RiverRasterizer.findLakes) dug in the
     * shape: those lie 48+ blocks from any river (DLAKE_CLEARANCE) and keep
     * the natural ground as it is, while an oxbow lies beside its river in
     * ground dug like a channel. A second receiver per node (a real loop in
     * the graph) breaks the receiver forest, as for splits.
     *
     * Returns the counters (OXBOW_TRIED ..).
     */
    private int[] computeOxbows(BaseHeight base, boolean[] used, float[] scale, double maxRise, java.util.List<SideChannel> sides,
                                java.util.List<double[]> courses, java.util.List<double[]> halfWidths, double[] pt) {
        int[] st = new int[OXBOW_STATS];
        double minQ = OXBOW_MIN_RATIO * widthDischarge;
        long salt = seed ^ 0x4F58424FL;
        for (int q = flow.order.length - 1; q >= 0; q--) {                      // sources first
            int a = flow.order[q];
            if (used[a] || !hasEdge(a) || lakeId[a] >= 0 || flow.discharge[a] < minQ) continue;
            if (Hash.unit(Hash.of(salt, key(a))) >= OXBOW_CHANCE) continue;
            int r = flow.receiver[a];
            if (r < 0 || flow.isOcean(r) || lakeId[r] >= 0 || used[r] || !hasEdge(r)) continue;
            if (scale != null && (scale[a] > 0 || scale[r] > 0)) continue;      // along a split reach
            // Not at the sea's level: on deltas (their land is under a block over the sea) and the tidal reach before
            // them (the user, 2026-12-20: "no oxbow lakes on deltas").
            if (level[a] <= 0 || level[r] <= 0) continue;
            st[OXBOW_TRIED]++;
            if (flow.filled[a] - flow.filled[r] > SPLIT_MAX_GRADE * arcLen[a]) { st[OXBOW_STEEP]++; continue; }
            curvePoint(a, 0.5, pt);
            double x0 = pt[0], z0 = pt[1], tx = pt[2], tz = pt[3];
            int lvl = levelOnEdge(a, 0.5);
            double hr = halfWidth[a];
            double hw = Math.max(OXBOW_HW_MIN, hr * (OXBOW_WIDTH_MIN + (OXBOW_WIDTH_MAX - OXBOW_WIDTH_MIN) * Hash.unit(Hash.of(salt, key(a), 1))));
            double rc = 2 * hr * (OXBOW_RADIUS_MIN + (OXBOW_RADIUS_MAX - OXBOW_RADIUS_MIN) * Hash.unit(Hash.of(salt, key(a), 2)));
            double elong = OXBOW_ELONG * (2 * Hash.unit(Hash.of(salt, key(a), 4)) - 1);
            rc = Math.max(rc, (hw + OXBOW_ISLAND_MIN) / (1 - Math.abs(elong) - OXBOW_WOBBLE));   // the land inside the loop
            double gap = OXBOW_GAP_MIN + (OXBOW_GAP_MAX - OXBOW_GAP_MIN) * Hash.unit(Hash.of(salt, key(a), 3));
            double lean = OXBOW_LEAN * Hash.unit(Hash.of(salt, key(a), 5));
            double phase = 2 * Math.PI * Hash.unit(Hash.of(salt, key(a), 6));
            double plug = OXBOW_PLUG_MIN + (OXBOW_PLUG_MAX - OXBOW_PLUG_MIN) * Hash.unit(Hash.of(salt, key(a), 7));
            int first = Hash.unit(Hash.of(salt, key(a), 8)) < 0.5 ? 1 : -1;
            int m = Math.max(16, (int) Math.ceil(rc * (1 + Math.abs(elong)) * (2 * Math.PI - 2 * gap) / OXBOW_SEG));
            for (int tries = 0; tries < 2; tries++) {
                int side = tries == 0 ? first : -first;
                double[] hws = new double[m + 1];
                double[] c = oxbowCourse(x0, z0, tx, tz, side, hr, hw, rc, gap, elong, lean, phase, plug, hws);
                // The floodplain on that side: how high the natural ground beside the
                // river lies above its water (the lake's ground is measured against it).
                double off = hr + BANK_FAR;
                double fp = Math.max(0, base.at(x0 - tz * side * off, z0 + tx * side * off) - lvl);
                int fail = oxbowFits(c, hws, lvl, a, fp, maxRise, base, courses, halfWidths);
                if (fail != 0) { st[fail]++; continue; }
                int[] lv = new int[m + 1];
                java.util.Arrays.fill(lv, lvl);
                sides.add(new SideChannel(c, hws, lv, new int[0], new int[0], 0, 0, a, a, 1.0));
                courses.add(c);
                halfWidths.add(hws);
                used[a] = used[r] = true;
                st[OXBOW_MADE]++;
                break;
            }
        }
        return st;
    }

    /**
     * Centre line of an oxbow lake beside the river point (x0, z0), flowing
     * along unit (tx, tz), on side +1 or -1 (of the normal (-tz, tx)), as x0,
     * z0, x1, z1, ...; its half widths into hwOut (whose length gives the
     * number of points). A loop round a centre on that side: radius rc,
     * stretched by elong across the river (shrunk along it; negative: the
     * other way), leaning downstream by lean, wobbling (OXBOW_WOBBLE), from
     * angle gap to 2 pi - gap measured from the direction back to the river,
     * so the gap (the old neck) faces the river and the horns point at it.
     * The horns narrow (OXBOW_HORN, OXBOW_TAPER). The centre is placed so the
     * water nearest the river (on a straight river) lies plug blocks from its
     * water's edge (hr: the river's half width).
     */
    private static double[] oxbowCourse(double x0, double z0, double tx, double tz, int side, double hr, double hw, double rc,
                                        double gap, double elong, double lean, double phase, double plug, double[] hwOut) {
        int m = hwOut.length - 1;
        double ux = -tz * side, uz = tx * side;                                 // away from the river
        double cl = Math.cos(lean), sl = Math.sin(lean);
        double axUx = ux * cl + tx * sl, axUz = uz * cl + tz * sl;              // the loop's axes, leaning downstream
        double axVx = tx * cl - ux * sl, axVz = tz * cl - uz * sl;
        double[] lx = new double[m + 1], lz = new double[m + 1];
        double nearest = Double.MAX_VALUE;
        for (int j = 0; j <= m; j++) {
            double phi = gap + (2 * Math.PI - 2 * gap) * j / m;
            double rad = rc * (1 + OXBOW_WOBBLE * Math.sin(3 * phi + phase));
            double au = -Math.cos(phi) * rad * (1 + elong), av = Math.sin(phi) * rad * (1 - elong);
            lx[j] = axUx * au + axVx * av;
            lz[j] = axUz * au + axVz * av;
            double s = (double) j / m;
            hwOut[j] = hw * (OXBOW_HORN + (1 - OXBOW_HORN) * Noise.smoothstep(0, OXBOW_TAPER, s) * Noise.smoothstep(0, OXBOW_TAPER, 1 - s));
            nearest = Math.min(nearest, lx[j] * ux + lz[j] * uz - hwOut[j]);
        }
        double d = hr + plug - nearest;                                         // centre's distance from the river's centre line
        double cx = x0 + ux * d, cz = z0 + uz * d;
        double[] out = new double[2 * (m + 1)];
        for (int j = 0; j <= m; j++) {
            out[2 * j] = cx + lx[j];
            out[2 * j + 1] = cz + lz[j];
        }
        return out;
    }

    /**
     * The tests of computeOxbows for one lake (centre line c, half widths hw,
     * level lvl, beside the river leaving node a, whose floodplain on that
     * side lies fp above its water): the sea and lakes as for a side channel;
     * banks of natural ground at or above the water all round, and the ground
     * flat and no higher above the water than the floodplain (SPLIT_MAX_RISE,
     * SPLIT_MAX_RELIEF); the river it was cut off from (any carrying
     * OXBOW_MAIN_SHARE of the water) at least OXBOW_PLUG_MIN of land away,
     * 2 more per block its level differs; every other river and side channel
     * SPLIT_CLEARANCE. Returns 0 or the failed test (OXBOW_SEA ..).
     */
    private int oxbowFits(double[] c, double[] hw, int lvl, int a, double fp, double maxRise, BaseHeight base,
                          java.util.List<double[]> courses, java.util.List<double[]> halfWidths) {
        int m = c.length / 2 - 1;
        double x0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, z0 = Double.MAX_VALUE, z1 = -Double.MAX_VALUE, hwMax = 0;
        double groundLow = Double.MAX_VALUE, groundHigh = -Double.MAX_VALUE;
        for (int j = 0; j <= m; j++) {
            double x = c[2 * j], z = c[2 * j + 1];
            x0 = Math.min(x0, x); x1 = Math.max(x1, x); z0 = Math.min(z0, z); z1 = Math.max(z1, z);
            hwMax = Math.max(hwMax, hw[j]);
            int ring = 1 + (int) ((hw[j] + SPLIT_CLEARANCE) / cellSize);
            int ni = (int) Math.floor(x / cellSize), nj = (int) Math.floor(z / cellSize);
            if (ni < ring || nj < ring || ni >= w - ring || nj >= h - ring) return OXBOW_SEA;
            for (int dj = -ring; dj <= ring; dj++) for (int di = -ring; di <= ring; di++) if (flow.isOcean((nj + dj) * w + ni + di)) return OXBOW_SEA;
            if (lakeWaterDistance(x, z) < hw[j] + SPLIT_CLEARANCE) return OXBOW_LAKE;
            int jp = Math.max(0, j - 1), jn = Math.min(m, j + 1);
            double dx = c[2 * jn] - c[2 * jp], dz = c[2 * jn + 1] - c[2 * jp + 1], dl = Math.max(1e-9, Math.hypot(dx, dz));
            if (!banksHold(base, x, z, -dz / dl, dx / dl, hw[j], lvl)) return OXBOW_BANKS;
            double g = base.at(x, z) - lvl;
            if (g > fp + maxRise) return OXBOW_RISE;
            groundLow = Math.min(groundLow, g);
            groundHigh = Math.max(groundHigh, g);
        }
        if (groundHigh - groundLow > SPLIT_MAX_RELIEF * maxRise / SPLIT_MAX_RISE) return OXBOW_RISE;
        // Rivers: the one it was cut off from only beyond the plug, any other well clear.
        double pad = 1.6 * maxHalfWidth + hwMax + SPLIT_CLEARANCE + 2 * cellSize;
        int i0 = Math.max(0, (int) Math.floor((x0 - pad) / cellSize)), i1 = Math.min(w - 1, (int) Math.floor((x1 + pad) / cellSize));
        int j0 = Math.max(0, (int) Math.floor((z0 - pad) / cellSize)), j1 = Math.min(h - 1, (int) Math.floor((z1 + pad) / cellSize));
        double qa = flow.discharge[a];
        for (int nj = j0; nj <= j1; nj++) {
            for (int ni = i0; ni <= i1; ni++) {
                int e = nj * w + ni;
                if (!hasEdge(e)) continue;
                int r = flow.receiver[e];
                double wide = (flow.isOcean(r) ? 1.6 : 1.15) * Math.max(halfWidth[e], halfWidth[r]);
                double need = flow.discharge[e] >= OXBOW_MAIN_SHARE * qa
                    ? OXBOW_PLUG_MIN + 2 * Math.max(Math.abs(level[e] - lvl), Math.abs(level[r] - lvl))
                    : SPLIT_CLEARANCE;
                for (int j = 0; j <= m; j++) {
                    if (centreLineDistance(e, c[2 * j], c[2 * j + 1]) < wide + hw[j] + need) return OXBOW_RIVERS;
                }
            }
        }
        // Side channels and oxbow lakes placed before.
        for (int s = 0; s < courses.size(); s++) {
            double[] o = courses.get(s), ow = halfWidths.get(s);
            double owMax = 0;
            for (double v : ow) owMax = Math.max(owMax, v);
            for (int j = 0; j <= m; j++) {
                if (courseDistance(o, c[2 * j], c[2 * j + 1]) < owMax + hw[j] + SPLIT_CLEARANCE) return OXBOW_SIDES;
            }
        }
        return 0;
    }

    // ---------------------------------------------------------------------
    // Delta distributaries: channels leaving a river on its delta and running
    // along a finger of land to the sea
    // ---------------------------------------------------------------------

    /** A distributary takes this share of the river's water (its width by the width law), at least DIST_MIN_HW half width. */
    static final double DIST_SHARE = 0.25, DIST_MIN_HW = 1.5;
    /** Land kept between a distributary and every other river, lake and side channel (blocks); from the river it leaves, only no overlap. */
    static final double DIST_CLEAR = 4.0;
    /** Sideways wander of the course, as a share of its length. */
    static final double DIST_WOBBLE = 0.03;
    /** The fork is looked for within this many nodes of the course's start, then up to DIST_FORK_DOWN nodes down to the sea's level. */
    static final int DIST_FORK_SEARCH = 2, DIST_FORK_DOWN = 4, DIST_FORK_LAND = 5;   // search 3, down 6 until the forks moved to each finger's branch point
    /** Past the finger's tip the channel goes on until open sea, at most this many nodes. */
    static final double DIST_EXTEND = 3;
    /**
     * The finger's land must run at least this share of its planned length.
     * Past it the channel runs on out to sea, between its small banks
     * (RiverRasterizer.DIST_BANK_W): a bird's-foot delta's claws (the user:
     * "make them look more like chicken feet ... apply a small bank to them so
     * they can be spotted"). DIST_SEA_RUN blocks, plus DIST_SEA_SHARE of the
     * course's length times the delta's purity: from 0 at river share
     * DIST_PURE_0 to 1 from DIST_PURE_1 (the user: "the size of claws needs to
     * depend on the purity of river domination, currently they are too big";
     * 24 blocks or 0.4 of the length, whichever more, before that; 12 with no
     * bank at first: lost in the sea as soon as the finger's land ended).
     */
    // (Purity from 0.5 to 0.9 until distributaries were kept to river shares
    // of 0.9 and over, Deltas.FINGER_CHANNEL_SHARE.)
    static final double DIST_MIN_LAND = 0.45, DIST_SEA_RUN = 6, DIST_SEA_SHARE = 0.25, DIST_PURE_0 = 0.88, DIST_PURE_1 = 1.0;

    /**
     * The talon (Deltas proposes one per river-dominated delta, kind 1): the
     * main river's own claw (the user: "the main talon is not getting banks,
     * it should as well"). The river's mouth near the delta's axis (the
     * biggest river within 2 nodes of it whose next node is the sea, its
     * water at the sea's level) goes on straight out to sea, between the
     * axis and its last edge's direction, as a distributary of the river's
     * own width: DIST_SEA_RUN + purity x DIST_SEA_SHARE x the axis's length
     * past the mouth, ending early where it would meet land. It is a side
     * channel like the claws, so it gets their banks; beside the river's last
     * edge out to sea too, which it overlaps.
     */
    private void computeTalon(double[] pc, double purity, BaseHeight base, float[] scale, java.util.List<SideChannel> sides,
                              java.util.List<double[]> courses, java.util.List<double[]> halfWidths) {
        talonStats[0]++;
        double mx = pc[0], mz = pc[1], dx = pc[2] - mx, dz = pc[3] - mz, len = Math.hypot(dx, dz);
        if (len < 1e-6) { talonStats[1]++; return; }
        double ux = dx / len, uz = dz / len;
        int i0 = Math.max(0, (int) Math.floor((Math.min(mx, pc[2]) - 2 * cellSize) / cellSize));
        int i1 = Math.min(w - 1, (int) Math.floor((Math.max(mx, pc[2]) + 2 * cellSize) / cellSize));
        int j0 = Math.max(0, (int) Math.floor((Math.min(mz, pc[3]) - 2 * cellSize) / cellSize));
        int j1 = Math.min(h - 1, (int) Math.floor((Math.max(mz, pc[3]) + 2 * cellSize) / cellSize));
        int a = -1;
        for (int j = j0; j <= j1; j++) {
            for (int i = i0; i <= i1; i++) {
                int k = j * w + i;
                if (!hasEdge(k) || lakeId[k] >= 0 || flow.isOcean(k) || !flow.isOcean(flow.receiver[k]) || level[k] != 0) continue;
                double t = Noise.clamp((px[k] - mx) * ux + (pz[k] - mz) * uz, 0, len);
                if (Math.hypot(px[k] - mx - ux * t, pz[k] - mz - uz * t) > 2 * cellSize) continue;
                if (a < 0 || flow.discharge[k] > flow.discharge[a]) a = k;
            }
        }
        if (a < 0 || (scale != null && scale[a] > 0)) { talonStats[1]++; return; }
        int b = flow.receiver[a];
        double ex = px[b] - px[a], ez = pz[b] - pz[a], el = Math.max(1e-6, Math.hypot(ex, ez));
        double cx = ex / el + ux, cz = ez / el + uz, cl = Math.max(1e-6, Math.hypot(cx, cz));
        cx /= cl;
        cz /= cl;
        java.util.ArrayList<Double> pts = new java.util.ArrayList<>();
        pts.add((double) px[a]);
        pts.add((double) pz[a]);
        pts.add((double) px[b]);
        pts.add((double) pz[b]);
        double run = 0, runMax = DIST_SEA_RUN + purity * TALON_SEA_SHARE * len;
        for (double x = px[b], z = pz[b]; run < runMax; run += CURVE_STEP) {
            x += cx * CURVE_STEP;
            z += cz * CURVE_STEP;
            int ni = (int) Math.floor(x / cellSize), nj = (int) Math.floor(z / cellSize);
            // Land ahead: it ends. (By the ground, not only the node: a node
            // counted as land whose ground lies under the sea ended the first
            // talon 20 blocks out, seed 2026 at -840 1564.)
            if (ni < 0 || nj < 0 || ni >= w || nj >= h) break;
            if (!flow.isOcean(nj * w + ni) && (base == null || base.at(x, z) > TALON_LAND)) break;
            pts.add(x);
            pts.add(z);
        }
        if (run < DIST_SEA_RUN) { talonStats[1]++; return; }
        double[] c = new double[pts.size()];
        for (int k = 0; k < c.length; k++) c[k] = pts.get(k);
        int m = c.length / 2 - 1;
        // As wide as the river's mouth (endWidth: 1.6 x at the sea): narrower,
        // the mouth's flared water covered the talon's banks for its first
        // 1.6 half widths out, and they never showed.
        double hw = endWidth(a, b);
        double[] hws = new double[m + 1];
        java.util.Arrays.fill(hws, hw);
        if (distributaryFits(c, hw, a, courses, halfWidths) != 0) { talonStats[2]++; return; }
        talonStats[3]++;
        sides.add(new SideChannel(c, hws, new int[m + 1], new int[0], new int[0], 0, 0, a, a, 1.0));
        courses.add(c);
        halfWidths.add(hws);
    }

    /** A talon ends where the ground ahead (BaseHeight) is over this (blocks): land. */
    static final double TALON_LAND = -0.5;
    /**
     * The talon's run out to sea, as a share of the delta's axis (times the
     * purity): longer than a claw's DIST_SEA_SHARE, as a claw has its finger's
     * land behind it and the talon starts at the coast (the user: "the main
     * talon of a river dominated delta is too small compared to the other
     * talons").
     */
    static final double TALON_SEA_SHARE = 0.6;

    /** Counters of computeTalon (tools): proposed, no mouth (or no sea run), did not fit, made. */
    public final int[] talonStats = new int[4];

    /**
     * Distributaries of the deltas (core.terrain.Deltas proposes one course
     * per bird's-foot finger: from the mouth to the finger's tip). Each leaves
     * the biggest river near the course's start, at the first node there at
     * the sea's level (it is still water at 0 all the way, so no steps), and
     * runs to the tip, wandering a little, then on into the sea. It takes
     * DIST_SHARE of the water. Accepted if it runs over land until near its
     * end (not into the sea early), keeps DIST_CLEAR of land from every other
     * river, lake water and side channel, and does not overlap the river it
     * leaves past the fork. Stored as a side channel from the fork (a = b =
     * the fork node), so the rasterizer, maps and biomes treat it as one.
     * The river itself keeps its width (rejected: narrowing it like a split
     * reach; a river's mouth widens anyway).
     */
    private void computeDistributaries(BaseHeight base, boolean[] used, float[] scale, java.util.List<SideChannel> sides,
                                       java.util.List<double[]> courses, java.util.List<double[]> halfWidths) {
        if (proposedDistributaries == null) return;
        java.util.List<double[]> talons = new java.util.ArrayList<>(), braids = new java.util.ArrayList<>(), tideNets = new java.util.ArrayList<>();
        java.util.List<Integer> forks = new java.util.ArrayList<>();
        for (double[] pc : proposedDistributaries) {
            // How purely the river dominates its delta: 0 at DIST_PURE_0 share, 1 from _1.
            double purity = Noise.smoothstep(DIST_PURE_0, DIST_PURE_1, pc.length > 4 ? pc[4] : 1.0);
            if (pc.length > 5 && pc[5] == 1) { talons.add(pc); continue; }        // after the claws (see below)
            if (pc.length > 5 && pc[5] == 2) { braids.add(pc); continue; }        // a tide delta's braid (computeBraids)
            if (pc.length > 5 && pc[5] == 3) { tideNets.add(pc); continue; }      // a tide-dominated delta's land (computeTideNet)
            // ---- the fork
            int ci = (int) Math.floor(pc[0] / cellSize), cj = (int) Math.floor(pc[1] / cellSize), fork = -1;
            double bestQ = 0;
            for (int j = Math.max(0, cj - DIST_FORK_SEARCH); j <= Math.min(h - 1, cj + DIST_FORK_SEARCH); j++) {
                for (int i = Math.max(0, ci - DIST_FORK_SEARCH); i <= Math.min(w - 1, ci + DIST_FORK_SEARCH); i++) {
                    int k = j * w + i;
                    if (!hasEdge(k) || lakeId[k] >= 0 || flow.isOcean(k) || flow.discharge[k] <= bestQ) continue;
                    bestQ = flow.discharge[k];
                    fork = k;
                }
            }
            for (int s = 0; s < DIST_FORK_DOWN && fork >= 0 && level[fork] > 0; s++) {
                int r = flow.receiver[fork];
                fork = r < 0 || flow.isOcean(r) || !hasEdge(r) ? -1 : r;
            }
            // The fork stands on land: at least DIST_FORK_LAND of its 8
            // neighbours land (the user: splits "many times ... in the middle
            // of the ocean": the walk down to the sea's level reached the
            // delta's front).
            if (fork >= 0) {
                int fi = fork % w, fj = fork / w, land = 0;
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                    int ii = fi + di, jj = fj + dj;
                    if ((di != 0 || dj != 0) && ii >= 0 && jj >= 0 && ii < w && jj < h && !flow.isOcean(jj * w + ii)) land++;
                }
                if (land < DIST_FORK_LAND) fork = -1;
            }
            distStats[0]++;
            if (fork < 0) { distStats[1]++; continue; }
            if (level[fork] != 0 || used[fork] || (scale != null && scale[fork] > 0)) { distStats[2]++; continue; }
            // ---- the course: from the fork to the mouth, then along the finger
            //      as far as its land goes, then on into the sea. (First a
            //      straight line from the fork to the planned tip, rejected if
            //      it met the sea before 0.7 of the way: the fingers narrow
            //      and end sooner, and most courses failed.)
            double mx = pc[0], mz = pc[1], dx = pc[2] - mx, dz = pc[3] - mz, len = Math.hypot(dx, dz);
            if (len < 3 * cellSize) { distStats[3]++; continue; }
            double ux = dx / len, uz = dz / len;
            double phase = 2 * Math.PI * Hash.unit(Hash.of(seed ^ 0x44495354L, fork));
            java.util.ArrayList<Double> pts = new java.util.ArrayList<>();
            double fx = px[fork], fz = pz[fork];
            pts.add(fx);
            pts.add(fz);
            // Join the finger's line where the fork projects onto it (not back at
            // the mouth: from a fork further down, that retraced the river).
            double s0 = Math.max(0, (fx - mx) * ux + (fz - mz) * uz) + CURVE_STEP;
            double landEnd = -1, seaRun = 0, seaRunMax = DIST_SEA_RUN + purity * DIST_SEA_SHARE * len;
            for (double s = s0; s <= len + DIST_EXTEND * cellSize + seaRunMax; s += CURVE_STEP) {
                double off = DIST_WOBBLE * len * Math.sin(2 * Math.PI * s / len + phase) * Math.sin(Math.PI * Math.min(1, s / len));
                double x = mx + ux * s - uz * off, z = mz + uz * s + ux * off;
                int ni = (int) Math.floor(x / cellSize), nj = (int) Math.floor(z / cellSize);
                if (ni < 0 || nj < 0 || ni >= w || nj >= h) break;
                pts.add(x);
                pts.add(z);
                if (flow.isOcean(nj * w + ni)) {
                    if (landEnd < 0) landEnd = s;
                    if ((seaRun += CURVE_STEP) >= seaRunMax) break;             // out at sea: done
                } else if (landEnd < 0) seaRun = 0;
            }
            if (landEnd < DIST_MIN_LAND * len) { distStats[4]++; continue; }   // the finger's land is too short (or never ends)
            double[] c = new double[pts.size()];
            for (int k = 0; k < c.length; k++) c[k] = pts.get(k);
            int m = c.length / 2 - 1;
            double hw = Math.max(DIST_MIN_HW, halfWidth[fork] * StrictMath.pow(DIST_SHARE, p.widthExp));
            double[] hws = new double[m + 1];
            java.util.Arrays.fill(hws, hw);
            int why = distributaryFits(c, hw, fork, courses, halfWidths);
            if (why != 0) { distStats[why]++; continue; }
            distStats[9]++;
            sides.add(new SideChannel(c, hws, new int[m + 1], new int[0], new int[0], 0, 0, fork, fork, 1.0));
            courses.add(c);
            halfWidths.add(hws);
            forks.add(fork);
            // (The fork is not marked used: a delta's other fingers leave from it too.)
        }
        // The river loses the water each distributary takes (the user: "when
        // it splits, make it lose some size"): below every fork, down to the
        // sea, its width by the width law for 1 - DIST_SHARE of the water.
        // (It kept its width at first, the mouth widening anyway; then the
        // main talon came out as wide as the whole river.) The edge leaving
        // the fork narrows along its length (endWidth: the next node's width).
        double keep = StrictMath.pow(1.0 - DIST_SHARE, p.widthExp);
        for (int fork : forks) {
            for (int r = flow.receiver[fork], s = 0; r >= 0 && !flow.isOcean(r) && s < 64; r = flow.receiver[r], s++) {
                halfWidth[r] = (float) Math.max(DIST_MIN_HW, halfWidth[r] * keep);
                depth[r] = (float) depthForWidth(2 * halfWidth[r]);
            }
        }
        // Then the talons (Deltas proposes them first, but they are built
        // last, as wide as the river's narrowed mouth).
        for (double[] pc : talons) {
            double purity = Noise.smoothstep(DIST_PURE_0, DIST_PURE_1, pc.length > 4 ? pc[4] : 1.0);
            computeTalon(pc, purity, base, scale, sides, courses, halfWidths);
        }
        computeBraids(braids, base, scale, sides, courses, halfWidths);
        for (double[] tn : tideNets) computeTideNet(tn, base, sides, courses, halfWidths);
    }

    // ---- tide-dominated deltas: a net of channels over their whole land ----

    /** The channel net is planned on a grid of this many blocks. */
    static final double NET_RES = 4.0;
    /**
     * No delta land farther than this (blocks) from water: a channel's centre
     * line, a river or the sea (the user, 2026-12-19: on a tide-dominated delta
     * "there cant be a place in it (land part) that doesnt have a river 10
     * blocks away").
     */
    static final double NET_COVER = 20.0;
    /**
     * ... where the delta meets the sea; NET_COVER_HEAD at its head, the land farthest from the sea, and between by
     * the distance to the sea, so the channels split more and more toward the sea (the user, 2026-12-20: "make it be
     * 50 blocks when the delta starts and 20 when it ends and reaches the sea"; until then about 20 everywhere, and the
     * splits were as many at the head as at the front).
     */
    static final double NET_COVER_HEAD = 50.0;
    /** A channel's way costs 1 to 1 + 2 x NET_WANDER per block by a noise NET_WANDER_SIZE blocks across, so it wanders. */
    static final double NET_WANDER = 0.8, NET_WANDER_SIZE = 32.0;
    /**
     * ... and NET_ACROSS per block it does not gain toward the sea (straight-line distance over the delta), so channels
     * run mostly straight out to the sea (the user, 2026-12-20: "the web of splits and joins should show a greater
     * directionality towards the sea, they flow at points parallel to the beach, while they should be mostly running
     * perpendicular to it"; NET_WANDER was 2 and only heading away from the sea cost more).
     */
    static final double NET_ACROSS = 2.5;
    /** A course is averaged over this many grid cells either way (fewer near its ends). */
    static final int NET_SMOOTH = 3;
    /** Ground (blocks over the sea) beside a delta's nodes this low is its land too. */
    static final double NET_LOW = 3.0;
    /** From the water it leaves, each unit it heads away from the sea costs this much more: channels split off downstream. */
    static final double NET_UPHILL = 3.0;
    /** A channel's own water is drawn from 1 to NET_WATER_MAX (log-even); its half width is NET_HW_UNIT x the root of all it carries, at least DIST_MIN_HW. */
    static final double NET_WATER_MAX = 6.0, NET_HW_UNIT = 1.2;
    /** A channel joining a narrower one narrows to it by at most this (half width per block along it). */
    static final double NET_TAPER = 0.05;
    static final double NET_SEA_WIDEN = 5.0;
    /** A river crossing the delta narrows to this share of its half width at the sea. */
    static final double NET_TRUNK_END = 0.3;
    /** At most this many channels per delta. */
    static final int NET_MAX = 800;
    /** Counters of computeTideNet (tools): deltas, channels, channels ending in other water (joins), land cells left uncovered, channels dropped (no way to the sea), channels cut short. */
    public final int[] netStats = new int[6];

    /** The net's steps: 16 directions (8 neighbours and the knight's moves), so ways are not bent to the grid's 8. */
    private static final int[] NET_DI = {1, 1, 0, -1, -1, -1, 0, 1, 2, 1, -1, -2, -2, -1, 1, 2},
                               NET_DJ = {0, 1, 1, 1, 0, -1, -1, -1, 1, 2, 2, 1, -1, -2, -2, -1};

    /** The cells from a to b (one step of netRelax), b last: a knight's move goes through its middle cell. */
    private static int[] netStep(int a, int b, int gw) {
        int di = b % gw - a % gw, dj = b / gw - a / gw;
        if (Math.abs(di) < 2 && Math.abs(dj) < 2) return new int[] {b};
        return new int[] {(a / gw + dj / 2) * gw + a % gw + di / 2, b};
    }

    /** How near to water land at straight distance dS from the sea must lie (blocks): NET_COVER at the sea to NET_COVER_HEAD at the farthest, D. */
    private static double netCoverAt(double dS, double D) {
        double t = D > 0 && dS < Double.MAX_VALUE ? Math.max(0, Math.min(1, dS / D)) : 0;
        return NET_COVER + (NET_COVER_HEAD - NET_COVER) * t;
    }

    /** Of a step of length len from cell from to cell to, the part not gained toward the sea (dS: straight distance to it), 0 .. 2 len. */
    private static double netAcross(double[] dS, int from, int to, double len) {
        if (dS[from] == Double.MAX_VALUE || dS[to] == Double.MAX_VALUE) return 0;
        return Math.max(0, len - (dS[from] - dS[to]));
    }

    private interface NetCost {
        double step(int from, int to, double len);
    }

    /** Dijkstra over land cells (type 1) of the net's grid from what is in pq, lowering dist (and par, src, gen from the cell it comes from). */
    private static void netRelax(java.util.PriorityQueue<double[]> pq, double[] dist, int[] par, int[] src, int[] gen, byte[] type,
                                 int gw, int gh, NetCost cost) {
        while (!pq.isEmpty()) {
            double[] e = pq.poll();
            int c = (int) e[1];
            if (e[0] > dist[c]) continue;
            int ci = c % gw, cj = c / gw;
            for (int d = 0; d < NET_DI.length; d++) {
                int di = NET_DI[d], dj = NET_DJ[d], ii = ci + di, jj = cj + dj;
                if (ii < 0 || jj < 0 || ii >= gw || jj >= gh) continue;
                int q = jj * gw + ii;
                if (type[q] != 1) continue;
                if ((Math.abs(di) == 2 || Math.abs(dj) == 2) && type[(cj + dj / 2) * gw + ci + di / 2] == 0) continue;   // (a knight's move over land only)
                double nd = dist[c] + cost.step(c, q, Math.hypot(di, dj) * NET_RES);
                if (nd < dist[q]) {
                    dist[q] = nd;
                    if (par != null) par[q] = c;
                    if (src != null) src[q] = src[c];
                    if (gen != null) gen[q] = gen[c];
                    pq.add(new double[] {nd, q});
                }
            }
        }
    }

    /**
     * A tide-dominated delta's channels (core.terrain.Deltas proposes its land:
     * {head x, head z, 1, -1, 0, 3, 0, node centres...}). Planned on a grid of
     * NET_RES blocks over its land (ground over the sea, under BRAID_MAX_H):
     * while some land lies farther than NET_COVER from water, a channel is laid
     * through the farthest point. Upstream it leaves the nearest river (at the
     * sea's level) or channel, heading seaward (NET_UPHILL): a split. Downstream
     * it runs the least wandering way to the sea, ending where it meets another
     * channel or river first: a join. Ways to the sea from nearby points share
     * their last stretches, so channels join toward the delta's front and leave
     * islands between them. Each is a side channel of still water at the sea's
     * level from the river it splits off (as a braid's lanes, no banks), as
     * wide as the water it carries (its own, and that of every channel joining
     * it upstream), never wider than the water it leaves; rivers on
     * the delta narrow toward the sea (NET_TRUNK_END), so none stands out.
     */
    private void computeTideNet(double[] pc, BaseHeight base, java.util.List<SideChannel> sides,
                                java.util.List<double[]> courses, java.util.List<double[]> halfWidths) {
        int nodes = (pc.length - 7) / 2;
        if (nodes <= 0 || base == null) return;
        netStats[0]++;
        boolean[] own = new boolean[w * h];
        double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, minZ = Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (int q = 0; q < nodes; q++) {
            int ni = (int) Math.floor(pc[7 + 2 * q] / cellSize), nj = (int) Math.floor(pc[8 + 2 * q] / cellSize);
            if (ni < 0 || nj < 0 || ni >= w || nj >= h) continue;
            own[nj * w + ni] = true;
            minX = Math.min(minX, ni * cellSize);
            maxX = Math.max(maxX, (ni + 1) * cellSize);
            minZ = Math.min(minZ, nj * cellSize);
            maxZ = Math.max(maxZ, (nj + 1) * cellSize);
        }
        if (minX > maxX) return;
        double pad = 2 * cellSize, gx0 = minX - pad, gz0 = minZ - pad;
        int gw = (int) Math.ceil((maxX - minX + 2 * pad) / NET_RES), gh = (int) Math.ceil((maxZ - minZ + 2 * pad) / NET_RES), G = gw * gh;
        // ---- the grid: 0 not for channels, 1 delta land, 2 sea, 3 water a channel may leave (rivers
        //      and side channels at the sea's level), 4 other water (higher rivers)
        byte[] type = new byte[G];
        int[] fork = new int[G], gen = new int[G];
        java.util.Arrays.fill(fork, -1);
        for (int c = 0; c < G; c++) {
            double x = gx0 + (c % gw + 0.5) * NET_RES, z = gz0 + (c / gw + 0.5) * NET_RES;
            int ni = (int) Math.floor(x / cellSize), nj = (int) Math.floor(z / cellSize);
            if (ni < 0 || nj < 0 || ni >= w || nj >= h) continue;
            int k = nj * w + ni;
            if (flow.isOcean(k)) { type[c] = 2; continue; }
            if (lakeId[k] >= 0) continue;
            double g = base.at(x, z);
            if (g < 0) { type[c] = 2; continue; }
            boolean near = false;                                            // low ground beside the delta's nodes counts too (its edge then follows the ground, not the nodes)
            for (int dj = -1; dj <= 1 && !near && g <= NET_LOW; dj++) for (int di = -1; di <= 1 && !near; di++) {
                int ii = ni + di, jj = nj + dj;
                near = ii >= 0 && jj >= 0 && ii < w && jj < h && own[jj * w + ii];
            }
            if ((own[k] && g <= BRAID_MAX_H) || near) type[c] = 1;
        }
        // ---- rivers across the delta narrow toward the sea, to NET_TRUNK_END of their width: the net takes their
        //      water, and the river is one channel among many (the user, 2026-12-19: "it is pretty clear where the
        //      main origin river is")
        {
            int[] toSea = new int[w * h];
            int deepest = 0;
            for (int k = 0; k < w * h; k++) {
                if (!own[k] || !hasEdge(k) || halfWidth[k] <= 0 || level[k] > 0 || lakeId[k] >= 0 || flow.isOcean(k)) continue;
                int d = 0;
                for (int c = k; c >= 0 && !flow.isOcean(c) && d < 64; c = flow.receiver[c]) d++;
                toSea[k] = d;
                deepest = Math.max(deepest, d);
            }
            for (int k = 0; k < w * h; k++) {
                if (toSea[k] == 0) continue;
                double t = (toSea[k] - 1) / Math.max(1.0, deepest - 1), f = NET_TRUNK_END + (1 - NET_TRUNK_END) * t * t;   // (most of it early: it gives its water to the net)
                halfWidth[k] = (float) Math.max(DIST_MIN_HW, halfWidth[k] * f);
                depth[k] = (float) depthForWidth(2 * halfWidth[k]);
            }
        }
        int ni0 = Math.max(0, (int) Math.floor(gx0 / cellSize) - 1), ni1 = Math.min(w - 1, (int) Math.floor((gx0 + gw * NET_RES) / cellSize) + 1);
        int nj0 = Math.max(0, (int) Math.floor(gz0 / cellSize) - 1), nj1 = Math.min(h - 1, (int) Math.floor((gz0 + gh * NET_RES) / cellSize) + 1);
        for (int nj = nj0; nj <= nj1; nj++) for (int ni = ni0; ni <= ni1; ni++) {
            int k = nj * w + ni;
            if (!hasEdge(k) || halfWidth[k] <= 0 || lakeId[k] >= 0 || flow.isOcean(k)) continue;
            byte t = (byte) (level[k] <= 0 ? 3 : 4);
            int o = curveStart[k];
            for (int q = 0; q < curveCount[k]; q++) netMark(type, fork, gen, gx0, gz0, gw, gh, curveX[o + q], curveZ[o + q], halfWidth[k], t, k, 0);
        }
        for (int s = 0; s < Math.min(sides.size(), courses.size()); s++) {
            SideChannel sc = sides.get(s);
            double[] c = courses.get(s), hw = halfWidths.get(s);
            byte t = (byte) (sc.level().length > 0 && sc.level()[0] <= 0 ? 3 : 4);
            for (int q = 0; q + 1 < c.length / 2; q++) {
                double len = Math.hypot(c[2 * q + 2] - c[2 * q], c[2 * q + 3] - c[2 * q + 1]);
                int steps = Math.max(1, (int) Math.ceil(len / (NET_RES / 2)));
                for (int st = 0; st <= steps; st++) {
                    double f = (double) st / steps;
                    netMark(type, fork, gen, gx0, gz0, gw, gh, c[2 * q] + f * (c[2 * q + 2] - c[2 * q]), c[2 * q + 1] + f * (c[2 * q + 3] - c[2 * q + 1]),
                        hw[Math.min(q, hw.length - 1)], t, sc.a(), s + 1);
                }
            }
        }
        final long ns = Hash.of(seed, 0x4E45544CL);
        double[] wander = new double[G];
        for (int c = 0; c < G; c++) {
            double x = gx0 + (c % gw + 0.5) * NET_RES, z = gz0 + (c / gw + 0.5) * NET_RES;
            wander[c] = 1 + NET_WANDER * (1 + Noise.fbm(ns, x / NET_WANDER_SIZE, z / NET_WANDER_SIZE, 2));
        }
        java.util.PriorityQueue<double[]> pq = new java.util.PriorityQueue<>((p, q) -> Double.compare(p[0], q[0]));
        // ---- the straight distance to the sea over the delta (land and water), and the farthest land's
        byte[] all = new byte[G];
        for (int c = 0; c < G; c++) all[c] = (byte) (type[c] == 2 ? 2 : type[c] != 0 ? 1 : 0);
        double[] dS = new double[G];
        java.util.Arrays.fill(dS, Double.MAX_VALUE);
        for (int c = 0; c < G; c++) if (all[c] == 2) { dS[c] = 0; pq.add(new double[] {0, c}); }
        netRelax(pq, dS, null, null, null, all, gw, gh, (a, b, len) -> len);
        double D = 0;
        for (int c = 0; c < G; c++) if (type[c] == 1 && dS[c] < Double.MAX_VALUE) D = Math.max(D, dS[c]);
        final double fD = D;
        // ---- the way to the sea from every land cell (wandering a little, mostly straight out: NET_ACROSS)
        double[] dSea = new double[G];
        int[] seaPar = new int[G];
        java.util.Arrays.fill(dSea, Double.MAX_VALUE);
        java.util.Arrays.fill(seaPar, -1);
        for (int c = 0; c < G; c++) if (type[c] == 2) { dSea[c] = 0; pq.add(new double[] {0, c}); }
        netRelax(pq, dSea, seaPar, null, null, type, gw, gh, (a, b, len) -> len * wander[b] + NET_ACROSS * netAcross(dS, b, a, len));
        // ---- how far each land cell is from water
        double[] wd = new double[G];
        java.util.Arrays.fill(wd, Double.MAX_VALUE);
        for (int c = 0; c < G; c++) if (type[c] >= 2) { wd[c] = 0; pq.add(new double[] {0, c}); }
        netRelax(pq, wd, null, null, null, type, gw, gh, (a, b, len) -> len);
        // ---- the way up to water a channel may leave (seaward from there)
        double[] up = new double[G];
        int[] upPar = new int[G];
        java.util.Arrays.fill(up, Double.MAX_VALUE);
        java.util.Arrays.fill(upPar, -1);
        NetCost upCost = (a, b, len) -> len * wander[b] + NET_UPHILL * Math.max(0, dSea[b] - dSea[a]) + NET_ACROSS * netAcross(dS, a, b, len);
        for (int c = 0; c < G; c++) if (type[c] == 3) { up[c] = 0; pq.add(new double[] {0, c}); }
        netRelax(pq, up, upPar, fork, gen, type, gw, gh, upCost);
        // ---- channels through the farthest land until all of it is near water
        boolean[] chan = new boolean[G];
        int[] chanOf = new int[G], chanPos = new int[G];                     // the course (courses index) through a channel cell, and where along its path
        int[] stamp = new int[G];
        final int netStart = courses.size(), sideStart = sides.size();
        java.util.List<Integer> nPath = new java.util.ArrayList<>();        // per channel of the net: its path's cells
        java.util.List<Integer> nEnd = new java.util.ArrayList<>();         // ... how it ends: 0 sea, 1 water at the sea's level, 2 a channel of the net, 3 elsewhere (land, higher water)
        java.util.List<double[]> nInfo = new java.util.ArrayList<>();       // ... {own water, river node, leaves course, at, joins course, at}
        for (int made = 0, iter = 0; made < NET_MAX; ) {
            iter++;
            int seedCell = -1;
            double far = 1;                                                  // the land farthest past its cover (netCoverAt)
            for (int c = 0; c < G; c++) {
                if (type[c] != 1 || chan[c] || dSea[c] == Double.MAX_VALUE) continue;
                double r = wd[c] / netCoverAt(dS[c], fD);
                if (r > far) { far = r; seedCell = c; }
            }
            if (seedCell < 0) break;
            if (up[seedCell] == Double.MAX_VALUE) {                          // no water to leave: left as land
                netStats[3]++;
                wd[seedCell] = 0;
                pq.add(new double[] {0, seedCell});
                netRelax(pq, wd, null, null, null, type, gw, gh, (a, b, len) -> len);
                continue;
            }
            java.util.List<Integer> path = new java.util.ArrayList<>();
            for (int c = seedCell; ; ) {                                     // from the seed up to the water it leaves
                path.add(c);
                int p = upPar[c];
                if (p < 0) break;
                int[] st = netStep(p, c, gw);
                if (st.length > 1) path.add(st[0]);
                c = p;
            }
            java.util.Collections.reverse(path);
            for (int c : path) stamp[c] = iter;
            boolean join = false;
            down:
            for (int prev = seedCell, c = seaPar[seedCell]; c >= 0; prev = c, c = seaPar[c]) {
                for (int x : netStep(prev, c, gw)) {
                    if (stamp[x] == iter) break down;                         // (back onto itself: ends here)
                    path.add(x);
                    if (type[x] != 1 || chan[x]) { join = type[x] != 2; break down; }
                }
            }
            if (path.size() < 2) { wd[seedCell] = 0; continue; }
            int fk = fork[seedCell], gn = gen[seedCell];
            // ---- the course: cell centres averaged (narrowing to the ends, which stay), every other
            //      one, its corners cut twice (Chaikin)
            int m = path.size();
            double[] cx = new double[m], cz = new double[m];
            for (int q = 0; q < m; q++) {
                int r0 = Math.min(NET_SMOOTH, Math.min(q, m - 1 - q));
                double sx = 0, sz = 0;
                for (int r = q - r0; r <= q + r0; r++) {
                    sx += path.get(r) % gw;
                    sz += path.get(r) / gw;
                }
                cx[q] = gx0 + (sx / (2 * r0 + 1) + 0.5) * NET_RES;
                cz[q] = gz0 + (sz / (2 * r0 + 1) + 0.5) * NET_RES;
            }
            java.util.List<double[]> line = new java.util.ArrayList<>();
            for (int q = 0; q < m; q++) if (q % 2 == 0 || q == m - 1) line.add(new double[] {cx[q], cz[q]});
            for (int it = 0; it < 2 && line.size() > 2; it++) {
                java.util.List<double[]> cut = new java.util.ArrayList<>();
                cut.add(line.get(0));
                for (int q = 0; q + 1 < line.size(); q++) {
                    double[] p0 = line.get(q), p1 = line.get(q + 1);
                    if (q > 0) cut.add(new double[] {0.75 * p0[0] + 0.25 * p1[0], 0.75 * p0[1] + 0.25 * p1[1]});
                    if (q + 2 < line.size()) cut.add(new double[] {0.25 * p0[0] + 0.75 * p1[0], 0.25 * p0[1] + 0.75 * p1[1]});
                }
                cut.add(line.get(line.size() - 1));
                line = cut;
            }
            // Its ends on the drawn courses of the channels it leaves and joins (smoothing moved them off their cells).
            int first = path.get(0), last = path.get(m - 1);
            if (type[first] == 1 && chan[first]) line.set(0, netNearest(courses.get(chanOf[first]), line.get(0)));
            if (type[last] == 1 && chan[last]) line.set(line.size() - 1, netNearest(courses.get(chanOf[last]), line.get(line.size() - 1)));
            java.util.List<Double> pts = new java.util.ArrayList<>();
            for (double[] p : line) { pts.add(p[0]); pts.add(p[1]); }
            if (type[path.get(m - 1)] == 2 && m >= 2) {                      // on into the sea
                double ex = cx[m - 1] - cx[m - 2], ez = cz[m - 1] - cz[m - 2], el = Math.max(1e-9, Math.hypot(ex, ez));
                pts.add(cx[m - 1] + ex / el * 2 * NET_RES);
                pts.add(cz[m - 1] + ez / el * 2 * NET_RES);
            }
            double[] course = new double[pts.size()];
            for (int q = 0; q < course.length; q++) course[q] = pts.get(q);
            int pn = course.length / 2;
            double[] hws = new double[pn];                                   // (set at the end, by the water each part carries)
            java.util.Arrays.fill(hws, DIST_MIN_HW);
            // What it leaves and what it joins: a course of this net and where along it (path index), else a
            // side channel from before (position -1), else a river or the sea (-1).
            int srcC = type[first] == 1 && chan[first] ? chanOf[first] : type[first] >= 3 && gen[first] > 0 ? gen[first] - 1 : -1;
            int srcP = type[first] == 1 && chan[first] ? chanPos[first] : -1;
            int joinC = type[last] == 1 && chan[last] ? chanOf[last] : -1, joinP = joinC >= 0 ? chanPos[last] : -1;
            nPath.add(m);
            nEnd.add(type[last] == 2 ? 0 : type[last] == 3 ? 1 : type[last] == 1 && chan[last] ? 2 : 3);
            double joinW = joinC < 0 && type[last] >= 3 ? (gen[last] > 0 ? halfWidths.get(gen[last] - 1)[0] : fork[last] >= 0 ? halfWidth[fork[last]] : -1) : -1;
            nInfo.add(new double[] {Math.exp(Math.log(NET_WATER_MAX) * Hash.unit(Hash.of(ns, iter))), fk, srcC, srcP, joinC, joinP, joinW});
            sides.add(new SideChannel(course, hws, new int[pn], new int[0], new int[0], 0, 0, fk, fk, 1.0));
            braidSides.set(sides.size() - 1);
            courses.add(course);
            halfWidths.add(hws);
            made++;
            netStats[1]++;
            if (join) netStats[2]++;
            // ---- it is water now: nearer water for the land round it, and water later channels may leave
            for (int q = 0; q < m; q++) {
                int c = path.get(q);
                if (type[c] != 1) continue;
                if (chan[c]) continue;                                       // (its own ends: the other channel's)
                chan[c] = true;
                chanOf[c] = courses.size() - 1;
                chanPos[c] = q;
                wd[c] = 0;
                pq.add(new double[] {0, c});
            }
            netRelax(pq, wd, null, null, null, type, gw, gh, (a, b, len) -> len);
            for (int c : path) {
                if (type[c] != 1 || up[c] == 0) continue;
                up[c] = 0;
                upPar[c] = -1;
                fork[c] = fk;
                gen[c] = courses.size();                                    // (its course's index + 1)
                pq.add(new double[] {0, c});
            }
            netRelax(pq, up, upPar, fork, gen, type, gw, gh, upCost);
        }
        // ---- widths by the water carried: a channel's own (1 to NET_WATER_MAX, a wide range), and below each
        //      join all the water of the channel joining (later channels join earlier ones: last first), as
        //      NET_HW_UNIT x its square root; never wider than the water it leaves where it leaves it.
        int N = nInfo.size();
        java.util.List<java.util.List<double[]>> inflow = new java.util.ArrayList<>();
        for (int i = 0; i < N; i++) inflow.add(new java.util.ArrayList<>());
        double[][] water = new double[N][];
        for (int i = N - 1; i >= 0; i--) {
            int m = nPath.get(i);
            double[] in = nInfo.get(i), add = new double[m], wv = new double[m];
            for (double[] f : inflow.get(i)) add[(int) Math.max(0, Math.min(m - 1, f[0]))] += f[1];
            double acc = in[0];
            for (int q = 0; q < m; q++) { acc += add[q]; wv[q] = acc; }
            water[i] = wv;
            int jc = (int) in[4];
            if (jc >= netStart && jc - netStart < i) inflow.get(jc - netStart).add(new double[] {in[5], acc});
        }
        for (int i = 0; i < N; i++) {
            double[] in = nInfo.get(i), c = courses.get(netStart + i), hws = halfWidths.get(netStart + i);
            int m = nPath.get(i), sc = (int) in[2];
            double from;
            if (sc >= netStart) {
                double[] sw = halfWidths.get(sc);
                int sm = nPath.get(sc - netStart);
                from = sw[(int) Math.round(Math.max(0, Math.min(1, in[3] / Math.max(1, sm - 1))) * (sw.length - 1))];
            } else if (sc >= 0) from = halfWidths.get(sc)[0];
            else from = in[1] >= 0 ? halfWidth[(int) in[1]] : DIST_MIN_HW;
            int pn = hws.length;
            double[] cum = new double[pn];
            for (int q = 1; q < pn; q++) cum[q] = cum[q - 1] + Math.hypot(c[2 * q] - c[2 * q - 2], c[2 * q + 1] - c[2 * q - 1]);
            double L = Math.max(1e-9, cum[pn - 1]);
            for (int q = 0; q < pn; q++) {
                int pos = Math.min(m - 1, (int) Math.round(cum[q] / L * (m - 1)));
                hws[q] = Math.max(DIST_MIN_HW, Math.min(from, NET_HW_UNIT * Math.sqrt(water[i][pos])));
            }
            // Joining a narrower channel (held to its own origin's width), it narrows to it on the way (else it ended
            // in it like a dead end). Channels join earlier ones, so that one's widths are final.
            int jc = (int) in[4];
            double rw = in[6];                                               // (a river or a side channel from before)
            if (jc >= netStart && jc - netStart < i) {
                double[] rwArr = halfWidths.get(jc);
                int rm = nPath.get(jc - netStart);
                rw = rwArr[(int) Math.round(Math.max(0, Math.min(1, in[5] / Math.max(1, rm - 1))) * (rwArr.length - 1))];
            }
            if (rw > 0) {
                for (int q = 0; q < pn; q++) hws[q] = Math.min(hws[q], Math.max(DIST_MIN_HW, rw + NET_TAPER * (L - cum[q])));
            }
        }
        // ---- all water widens toward the sea, to NET_SEA_WIDEN times at the coast (the user, 2026-12-19: "make the
        //      rivers grow in width as they approach the sea, up to triple", then "quintuple"). One factor by place, river and channels
        //      alike, so a split is still never wider than the water it leaves.
        java.util.function.DoubleBinaryOperator widen = (x, z) -> {
            int ci = (int) Math.floor((x - gx0) / NET_RES), cj = (int) Math.floor((z - gz0) / NET_RES);
            if (fD <= 0 || ci < 0 || cj < 0 || ci >= gw || cj >= gh || dS[cj * gw + ci] == Double.MAX_VALUE) return 1;
            return 1 + (NET_SEA_WIDEN - 1) * Math.max(0, Math.min(1, 1 - dS[cj * gw + ci] / fD));
        };
        for (int i = 0; i < N; i++) {
            double[] c = courses.get(netStart + i), hws = halfWidths.get(netStart + i);
            for (int q = 0; q < hws.length; q++) hws[q] *= widen.applyAsDouble(c[2 * q], c[2 * q + 1]);
        }
        for (int k = 0; k < w * h; k++) {
            if (!own[k] || !hasEdge(k) || halfWidth[k] <= 0 || level[k] > 0 || lakeId[k] >= 0 || flow.isOcean(k) || curveCount[k] == 0) continue;
            int o = curveStart[k] + curveCount[k] / 2;
            halfWidth[k] = (float) (halfWidth[k] * widen.applyAsDouble(curveX[o], curveZ[o]));
            depth[k] = (float) depthForWidth(2 * halfWidth[k]);
        }
        // ---- only water that reaches the sea stays (the user, 2026-12-20: "if a split leads anywhere that is not
        //      the sea or body of water that leads to the sea, you can remove it entirely"). ok[i]: how far along
        //      its path channel i's water still gets out (its end, or the farthest channel leaving it that does);
        //      -1 none. Past that it is cut; with nothing left it goes.
        int[] ok = new int[N], okBy = new int[N];
        java.util.Arrays.fill(ok, -1);
        java.util.Arrays.fill(okBy, -1);
        for (boolean changed = true; changed; ) {
            changed = false;
            for (int i = 0; i < N; i++) {
                int m = nPath.get(i), e = nEnd.get(i);
                if (ok[i] == m - 1) continue;
                double[] in = nInfo.get(i);
                int jc = (int) in[4] - netStart, best = ok[i], by = okBy[i];
                if (e <= 1 || (e == 2 && jc >= 0 && jc < N && ok[jc] >= (int) in[5])) { best = m - 1; by = -1; }
                else for (int k = i + 1; k < N; k++) {                     // (channels leaving it come after it)
                    double[] ik = nInfo.get(k);
                    if ((int) ik[2] == netStart + i && ok[k] >= 0 && (int) ik[3] > best) { best = (int) ik[3]; by = k; }
                }
                if (best != ok[i]) { ok[i] = best; okBy[i] = by; changed = true; }
            }
        }
        int write = 0;
        for (int i = 0; i < N; i++) {
            if (ok[i] < 1) { netStats[4]++; continue; }
            double[] c = courses.get(netStart + i), hws = halfWidths.get(netStart + i);
            if (okBy[i] >= 0) {                                              // cut where its last way out leaves it
                netStats[5]++;
                double[] cc = courses.get(netStart + okBy[i]);
                double[] at = netNearest(c, new double[] {cc[0], cc[1]});
                int pn = c.length / 2, s = 0;
                double best = Double.MAX_VALUE, bf = 0;
                for (int q = 0; q + 1 < pn; q++) {
                    double x0 = c[2 * q], z0 = c[2 * q + 1], dx = c[2 * q + 2] - x0, dz = c[2 * q + 3] - z0, l2 = dx * dx + dz * dz;
                    double f = l2 > 0 ? Math.max(0, Math.min(1, ((at[0] - x0) * dx + (at[1] - z0) * dz) / l2)) : 0;
                    double d = Math.hypot(x0 + dx * f - at[0], z0 + dz * f - at[1]);
                    if (d < best) { best = d; s = q; bf = f; }
                }
                double[] c2 = new double[2 * (s + 2)], h2 = new double[s + 2];
                System.arraycopy(c, 0, c2, 0, 2 * (s + 1));
                System.arraycopy(hws, 0, h2, 0, s + 1);
                c2[2 * s + 2] = at[0];
                c2[2 * s + 3] = at[1];
                h2[s + 1] = hws[s] + (hws[Math.min(s + 1, pn - 1)] - hws[s]) * bf;
                c = c2;
                hws = h2;
            }
            int fk = (int) nInfo.get(i)[1];
            sides.set(sideStart + write, new SideChannel(c, hws, new int[hws.length], new int[0], new int[0], 0, 0, fk, fk, 1.0));
            courses.set(netStart + write, c);
            halfWidths.set(netStart + write, hws);
            write++;
        }
        while (sides.size() > sideStart + write) sides.remove(sides.size() - 1);
        while (courses.size() > netStart + write) courses.remove(courses.size() - 1);
        while (halfWidths.size() > netStart + write) halfWidths.remove(halfWidths.size() - 1);
        braidSides.clear(sideStart, sideStart + N);
        braidSides.set(sideStart, sideStart + write);
    }
    /** The point of course c nearest p. */
    private static double[] netNearest(double[] c, double[] p) {
        double best = Double.MAX_VALUE, bx = c[0], bz = c[1];
        for (int i = 0; i + 1 < c.length / 2; i++) {
            double x0 = c[2 * i], z0 = c[2 * i + 1], dx = c[2 * i + 2] - x0, dz = c[2 * i + 3] - z0, l2 = dx * dx + dz * dz;
            double f = l2 > 0 ? Math.max(0, Math.min(1, ((p[0] - x0) * dx + (p[1] - z0) * dz) / l2)) : 0;
            double ex = x0 + dx * f, ez = z0 + dz * f, d = (ex - p[0]) * (ex - p[0]) + (ez - p[1]) * (ez - p[1]);
            if (d < best) { best = d; bx = ex; bz = ez; }
        }
        return new double[] {bx, bz};
    }

    /** Marks the net's grid cells within r (at least half a cell) of (x, z) as water of type t, from river node k, gen g (a cell already a source keeps its own). */
    private static void netMark(byte[] type, int[] fork, int[] gen, double gx0, double gz0, int gw, int gh, double x, double z, double r,
                                byte t, int k, int g) {
        r = Math.max(r, 0.5 * NET_RES);
        int i0 = (int) Math.floor((x - r - gx0) / NET_RES), i1 = (int) Math.floor((x + r - gx0) / NET_RES);
        int j0 = (int) Math.floor((z - r - gz0) / NET_RES), j1 = (int) Math.floor((z + r - gz0) / NET_RES);
        for (int j = Math.max(0, j0); j <= Math.min(gh - 1, j1); j++) for (int i = Math.max(0, i0); i <= Math.min(gw - 1, i1); i++) {
            double cx = gx0 + (i + 0.5) * NET_RES, cz = gz0 + (j + 0.5) * NET_RES;
            if (Math.hypot(cx - x, cz - z) > r) continue;
            int c = j * gw + i;
            if (type[c] == 3 || type[c] == 2) continue;
            type[c] = t;
            fork[c] = k;
            gen[c] = g;
        }
    }

    /** A braid lane must keep its ground (BaseHeight) under this (blocks): it cuts low delta land, never a hill. */
    static final double BRAID_MAX_H = 8.0;

    /**
     * A tide delta's braid (core.terrain.Deltas.braid): lanes {head x, head z,
     * water share, parent id (-1: the river), split s, 2, id, points...}, in
     * blocks from the grid origin, parents first, grouped by head. Per head:
     * the fork is the biggest river at the sea's level within 2 nodes of the
     * head. Each lane is a side channel from the fork (a = b = fork, still
     * water at 0, like the distributaries) as wide as its share of the river's
     * water by the width law. A lane splitting off the river starts at the
     * river's node nearest its first point (the routing need not run exactly
     * down the funnel's line). Lanes are built only if their parent was;
     * they need no land between them and their own braid or the river they
     * leave (they part from it), only DIST_CLEAR from lakes and from every
     * other channel, and ground under BRAID_MAX_H. Below each split level with
     * a lane made off the river, the river (down to the sea) keeps 1/(1 +
     * lanes made there) of its water: narrower, as distributaries narrow it.
     */
    private void computeBraids(java.util.List<double[]> braids, BaseHeight base, float[] scale, java.util.List<SideChannel> sides,
                               java.util.List<double[]> courses, java.util.List<double[]> halfWidths) {
        int i0 = 0;
        while (i0 < braids.size()) {
            double hx = braids.get(i0)[0], hz = braids.get(i0)[1];
            int i1 = i0;
            while (i1 < braids.size() && braids.get(i1)[0] == hx && braids.get(i1)[1] == hz) i1++;
            java.util.List<double[]> group = braids.subList(i0, i1);
            i0 = i1;
            braidStats[0] += group.size();
            // ---- the fork
            int ci = (int) Math.floor(hx / cellSize), cj = (int) Math.floor(hz / cellSize), fork = -1;
            for (int j = Math.max(0, cj - 2); j <= Math.min(h - 1, cj + 2); j++) {
                for (int i = Math.max(0, ci - 2); i <= Math.min(w - 1, ci + 2); i++) {
                    int k = j * w + i;
                    if (!hasEdge(k) || lakeId[k] >= 0 || flow.isOcean(k) || (scale != null && scale[k] > 0)) continue;
                    if (fork < 0 || flow.discharge[k] > flow.discharge[fork]) fork = k;
                }
            }
            // ... walked down to the sea's level (lanes are still water at 0);
            // lanes leaving the river above it are not made (see ownAt below).
            for (int s = 0; s < BRAID_FORK_DOWN && fork >= 0 && level[fork] > 0; s++) {
                int r = flow.receiver[fork];
                fork = r < 0 || flow.isOcean(r) || !hasEdge(r) ? -1 : r;
            }
            if (BRAID_DEBUG) System.err.printf("braid head %.0f %.0f: fork %d level %d lake %d%n", hx, hz, fork,
                fork >= 0 ? level[fork] : -99, fork >= 0 ? lakeId[fork] : -99);
            if (fork >= 0 && (level[fork] != 0 || lakeId[fork] >= 0)) fork = -1;
            if (fork < 0) { braidStats[1] += group.size(); continue; }
            java.util.List<Integer> own = new java.util.ArrayList<>();          // the river from the fork down to the sea
            for (int k = fork, s = 0; k >= 0 && !flow.isOcean(k) && s < 64; k = flow.receiver[k], s++) own.add(k);
            int groupStart = courses.size();
            java.util.Map<Integer, double[]> made = new java.util.LinkedHashMap<>();    // id -> course
            java.util.Map<Integer, Double> madeHw = new java.util.HashMap<>();
            java.util.Map<Integer, Double> madeShare = new java.util.HashMap<>();
            java.util.Map<Integer, double[]> info = new java.util.HashMap<>();       // id -> {parent, split s, own index}
            // ---- which lanes fit (parents before children)
            for (double[] pc : group) {
                int parent = (int) pc[3], id = (int) pc[6];
                if (parent >= 0 && !made.containsKey(parent)) { braidStats[2]++; continue; }
                java.util.List<Double> pts = new java.util.ArrayList<>();
                int ownAt = -1;
                if (parent < 0) {                                                // off the river: start at its nearest node
                    double best = Double.MAX_VALUE;
                    for (int q = 0; q < own.size(); q++) {
                        double d = Math.hypot(px[own.get(q)] - pc[7], pz[own.get(q)] - pc[8]);
                        if (d < best) { best = d; ownAt = q; }
                    }
                    if (BRAID_DEBUG) System.err.printf("braid head %.0f %.0f lane %d starts %.0f from the river (own %d nodes)%n", hx, hz, id, best, own.size());
                    // It leaves the river above the fork. (1.5 nodes until 2026-12-19: Deltas.routeThrough lays
                    // the braid along the river's way across a delta plain, smoothed, and the river's meanders
                    // took it 2-3 nodes off; a lane starts at the river regardless, its first stretch joining them.)
                    if (best > BRAID_START_MAX * cellSize) { braidStats[1]++; continue; }
                    pts.add((double) px[own.get(ownAt)]);
                    pts.add((double) pz[own.get(ownAt)]);
                }
                for (int q = 7; q < pc.length; q++) pts.add(pc[q]);
                double[] c = new double[pts.size()];
                for (int q = 0; q < c.length; q++) c[q] = pts.get(q);
                double hw = Math.max(DIST_MIN_HW, halfWidth[fork] * StrictMath.pow(pc[2], p.widthExp));
                int why = braidFits(c, hw, base, courses, halfWidths, groupStart);
                if (why == 0 && crowded(c, hw, made, madeHw)) why = 5;
                if (BRAID_DEBUG) System.err.printf("braid head %.0f %.0f lane %d parent %d share %.2f hw %.1f: %s%n", hx, hz, id, parent, pc[2], hw,
                    why == 0 ? "fits" : "fails " + why);
                if (why != 0) { braidStats[why]++; continue; }
                made.put(id, c);
                madeHw.put(id, hw);
                madeShare.put(id, pc[2]);
                info.put(id, new double[] {parent, pc[4], ownAt});
            }
            // ---- every lane that splits no further runs on to open sea; one
            //      that cannot reach it within BRAID_REACH is dropped (and its
            //      parent, left with no lanes below, is tried in turn). Lanes
            //      whose children were not made ended in the land; carried on
            //      regardless, they read as straight dead-end canals.
            java.util.Set<Integer> done = new java.util.HashSet<>();
            for (boolean changed = true; changed; ) {
                changed = false;
                for (int id : new java.util.ArrayList<>(made.keySet())) {
                    if (done.contains(id)) continue;
                    boolean leaf = true;
                    for (java.util.Map.Entry<Integer, double[]> ch : info.entrySet())
                        if (ch.getValue()[0] == id && made.containsKey(ch.getKey())) leaf = false;
                    if (!leaf) continue;
                    double[] ext = toSea(made.get(id));
                    if (ext == null) { made.remove(id); braidStats[7]++; if (BRAID_DEBUG) System.err.println("braid lane " + id + " dropped: no sea"); }
                    else { made.put(id, ext); done.add(id); }
                    changed = true;
                }
            }
            if (p.braidCatch) catchCreeks(fork, own, made, madeHw, madeShare);
            java.util.Map<Double, int[]> trunkSplits = new java.util.TreeMap<>(java.util.Collections.reverseOrder());   // split s -> {lanes made, own index}
            for (int id : made.keySet()) {
                double[] in = info.get(id);
                if (in[0] >= 0) continue;
                int[] t = trunkSplits.computeIfAbsent(in[1], x -> new int[] {0, Integer.MAX_VALUE});
                t[0]++;
                t[1] = Math.min(t[1], (int) in[2]);
            }
            braidStats[6] += made.size();
            for (java.util.Map.Entry<Integer, double[]> en : made.entrySet()) {
                double[] c = en.getValue();
                int m = c.length / 2 - 1;
                double[] hws = new double[m + 1];
                java.util.Arrays.fill(hws, madeHw.get(en.getKey()));
                sides.add(new SideChannel(c, hws, new int[m + 1], new int[0], new int[0], 0, 0, fork, fork, 1.0));
                braidSides.set(sides.size() - 1);
                courses.add(c);
                halfWidths.add(hws);
            }
            // The river below each split loses the lanes' water.
            double share = 1;
            int from = 0;
            for (int[] t : trunkSplits.values()) {
                for (int q = Math.max(from, 1); q < Math.min(t[1] + 1, own.size()); q++) narrow(own.get(q), share);
                from = Math.max(from, t[1] + 1);
                share /= 1 + t[0];
            }
            for (int q = Math.max(from, 1); q < own.size() && share < 1; q++) narrow(own.get(q), share);
        }
    }

    /**
     * Creeks and rivers that cross a braid's lanes end at the first lane they
     * cross, and the lane takes their water (wider by the width law). Before,
     * the routing carried them on across every lane to the braid's river
     * (the user, 2026-11-27: creeks "ignore the splits and just flow either
     * to sea or to the main river"; seed -1526188304311273387 at -472 -1135).
     *
     * A crossing is a link (node to its receiver, along its curve) that cuts
     * a lane's course. That link's curve is cut short where it meets the
     * lane's centre line (firstCrossing), so the creek ends in the lane and
     * not a few blocks past it (the user: "solve this", 2026-11-27; the
     * whole link was kept at first); from its receiver on down, the
     * links that now carry no other water lose their channel (halfWidth 0,
     * see hasEdge), until the braid's own river (own) or a node still fed by
     * another channel. Only links outside the braid's river; the fork's own
     * donors are left (they are the river). New worlds only
     * (RiverParams.braidCatch, WorldSettings.deltasV2).
     * Uncertain: the lane's channel is not deepened for the extra water, only
     * widened.
     */
    private void catchCreeks(int fork, java.util.List<Integer> own, java.util.Map<Integer, double[]> made,
                             java.util.Map<Integer, Double> madeHw, java.util.Map<Integer, Double> madeShare) {
        if (made.isEmpty()) return;
        java.util.Set<Integer> river = new java.util.HashSet<>(own);
        // The braid's bounding box (blocks), to keep the search small.
        double x0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, z0 = Double.MAX_VALUE, z1 = -Double.MAX_VALUE;
        for (double[] c : made.values()) for (int q = 0; q + 1 < c.length; q += 2) {
            x0 = Math.min(x0, c[q]); x1 = Math.max(x1, c[q]); z0 = Math.min(z0, c[q + 1]); z1 = Math.max(z1, c[q + 1]);
        }
        int i0 = Math.max(0, (int) Math.floor(x0 / cellSize) - 2), i1 = Math.min(w - 1, (int) Math.ceil(x1 / cellSize) + 2);
        int j0 = Math.max(0, (int) Math.floor(z0 / cellSize) - 2), j1 = Math.min(h - 1, (int) Math.ceil(z1 / cellSize) + 2);
        // ... and the river a few nodes up from the fork (its biggest donors): it feeds the braid.
        for (int c = fork, s = 0; c >= 0 && s < 8; s++) {
            int up = -1, ci = c % w, cj = c / w;
            for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                int ii = ci + di, jj = cj + dj;
                if ((di == 0 && dj == 0) || ii < 0 || jj < 0 || ii >= w || jj >= h) continue;
                int q = jj * w + ii;
                if (flow.receiver[q] == c && (up < 0 || flow.discharge[q] > flow.discharge[up])) up = q;
            }
            if (up >= 0) river.add(up);
            c = up;
        }
        // Every crossing link, upstream ones first (less water), so a creek
        // crossing two lanes ends at the first and the second link is cut.
        java.util.List<int[]> hits = new java.util.ArrayList<>();
        for (int j = j0; j <= j1; j++) {
            for (int i = i0; i <= i1; i++) {
                int a = j * w + i;
                if (river.contains(a) || !hasEdge(a)) continue;
                int b = flow.receiver[a];
                if (b < 0) continue;
                if (firstCrossing(made, a) != null) hits.add(new int[] {a});
            }
        }
        hits.sort((x, y) -> Double.compare(flow.discharge[x[0]], flow.discharge[y[0]]));
        java.util.Set<Integer> cut = new java.util.HashSet<>();
        double forkQ = Math.max(1e-9, flow.discharge[fork]);
        for (int[] hit : hits) {
            {
                int a = hit[0], b = flow.receiver[a];
                if (cut.contains(a)) continue;                               // below an earlier crossing: gone
                double[] cr = firstCrossing(made, a);
                int lane = (int) cr[0];
                // The creek's own curve ends where it meets the lane's centre
                // line: the points after the crossing are pulled onto it, so the
                // edge stops there (zero-length segments) instead of running on
                // to its receiver past the lane.
                int c0 = curveStart[a], cn = curveCount[a];
                for (int q = (int) cr[1] + 1; q < cn; q++) {
                    curveX[c0 + q] = (float) cr[2];
                    curveZ[c0 + q] = (float) cr[3];
                }
                // The lane takes the creek's water.
                double share = madeShare.get(lane) + flow.discharge[a] / forkQ;
                madeShare.put(lane, share);
                madeHw.put(lane, Math.max(madeHw.get(lane), Math.max(DIST_MIN_HW, halfWidth[fork] * StrictMath.pow(share, p.widthExp))));
                // Below the crossing: channels carrying only this creek go.
                for (int k = b, s = 0; k >= 0 && s < 64 && !river.contains(k) && !flow.isOcean(k); k = flow.receiver[k], s++) {
                    boolean fedElsewhere = false;
                    int ki = k % w, kj = k / w;
                    for (int dj = -1; dj <= 1 && !fedElsewhere; dj++) for (int di = -1; di <= 1; di++) {
                        int ii = ki + di, jj = kj + dj;
                        if ((di == 0 && dj == 0) || ii < 0 || jj < 0 || ii >= w || jj >= h) continue;
                        int q = jj * w + ii;
                        if (flow.receiver[q] == k && q != a && !cut.contains(q) && halfWidth[q] > 0) { fedElsewhere = true; break; }
                    }
                    if (fedElsewhere) break;
                    cut.add(k);
                    halfWidth[k] = 0;
                }
            }
        }
        if (BRAID_DEBUG) System.err.println("braid creeks: " + cut.size() + " links cut");
    }

    /**
     * Where edge a's curve first crosses a lane in `made`, going downstream:
     * {lane id, index of the curve segment, x, z of the crossing}, or null.
     */
    private double[] firstCrossing(java.util.Map<Integer, double[]> made, int a) {
        int c0 = curveStart[a], cn = curveCount[a];
        for (int s = 0; s + 1 < cn; s++) {
            double ax = curveX[c0 + s], az = curveZ[c0 + s], bx = curveX[c0 + s + 1], bz = curveZ[c0 + s + 1];
            double bestT = Double.MAX_VALUE;
            double[] best = null;
            for (java.util.Map.Entry<Integer, double[]> en : made.entrySet()) {
                double[] c = en.getValue();
                for (int q = 0; q + 3 < c.length; q += 2) {
                    double t = crossAt(ax, az, bx, bz, c[q], c[q + 1], c[q + 2], c[q + 3]);
                    if (t >= 0 && t < bestT) { bestT = t; best = new double[] {en.getKey(), s, ax + (bx - ax) * t, az + (bz - az) * t}; }
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    /** Share along a-b (0 .. 1) where segment a-b crosses segment c-d, or -1. */
    private static double crossAt(double ax, double az, double bx, double bz, double cx, double cz, double dx, double dz) {
        if (!segmentsCross(ax, az, bx, bz, cx, cz, dx, dz)) return -1;
        double rx = bx - ax, rz = bz - az, sx = dx - cx, sz = dz - cz;
        double den = rx * sz - rz * sx;
        if (Math.abs(den) < 1e-12) return -1;
        return ((cx - ax) * sz - (cz - az) * sx) / den;
    }

    private static boolean segmentsCross(double ax, double az, double bx, double bz, double cx, double cz, double dx, double dz) {
        double d1 = (dx - cx) * (az - cz) - (dz - cz) * (ax - cx), d2 = (dx - cx) * (bz - cz) - (dz - cz) * (bx - cx);
        double d3 = (bx - ax) * (cz - az) - (bz - az) * (cx - ax), d4 = (bx - ax) * (dz - az) - (bz - az) * (dx - ax);
        return (d1 > 0) != (d2 > 0) && (d3 > 0) != (d4 > 0);
    }

    static final boolean BRAID_DEBUG = Boolean.getBoolean("braid.debug");
    /** The braid's fork is walked down the river at most this many nodes to the sea's level. */
    static final int BRAID_FORK_DOWN = 6;
    /** A lane off the river starts at most this many nodes from it (computeBraids). */
    static final double BRAID_START_MAX = 4.0;
    /** Land kept between two lanes of one braid (blocks), past where a lane leaves its parent. */
    static final double BRAID_GAP = 3;

    /**
     * True if lane c (half width hw) comes within BRAID_GAP of land of a lane
     * of its own braid already made (by their widths: Deltas.braid spaces
     * lanes by nodes, and a big river's wide lanes could touch), away from
     * where c starts (it leaves its parent there, beside its sibling).
     */
    private boolean crowded(double[] c, double hw, java.util.Map<Integer, double[]> made, java.util.Map<Integer, Double> madeHw) {
        int m = c.length / 2 - 1;
        for (java.util.Map.Entry<Integer, double[]> en : made.entrySet()) {
            double[] o = en.getValue();
            double ow = madeHw.get(en.getKey()), apart = ow + hw + BRAID_GAP;
            for (int j = 0; j <= m; j += 2) {
                if (Math.hypot(c[2 * j] - c[0], c[2 * j + 1] - c[1]) < apart + 2 * hw + 8) continue;   // near its own start
                if (courseDistance(o, c[2 * j], c[2 * j + 1]) < apart) return true;
            }
        }
        return false;
    }

    /** A braid lane is carried on toward open sea at most this many blocks (toSea), and ends this far into it. */
    // (160 blocks at first: a lane carried that far over land read as a straight canal.)
    static final double BRAID_REACH = 64, BRAID_SEA_RUN = 12;

    /**
     * Course c carried on in its last direction until it has run
     * BRAID_SEA_RUN blocks over open sea (flow's ocean nodes), at most
     * BRAID_REACH blocks; null if it does not get there.
     */
    private double[] toSea(double[] c) {
        int m = c.length / 2 - 1;
        double x = c[2 * m], z = c[2 * m + 1], ddx = x - c[2 * m - 2], ddz = z - c[2 * m - 1], dl = Math.max(1e-9, Math.hypot(ddx, ddz));
        ddx /= dl;
        ddz /= dl;
        java.util.List<Double> more = new java.util.ArrayList<>();
        double sea = 0;
        for (double run = 0; run < BRAID_REACH && sea < BRAID_SEA_RUN; run += CURVE_STEP) {
            int ni = (int) Math.floor(x / cellSize), nj = (int) Math.floor(z / cellSize);
            if (ni < 0 || nj < 0 || ni >= w || nj >= h) break;
            if (flow.isOcean(nj * w + ni)) sea += CURVE_STEP;
            else sea = 0;
            x += ddx * CURVE_STEP;
            z += ddz * CURVE_STEP;
            more.add(x);
            more.add(z);
        }
        if (sea < BRAID_SEA_RUN) return null;
        double[] out = java.util.Arrays.copyOf(c, c.length + more.size());
        for (int q = 0; q < more.size(); q++) out[c.length + q] = more.get(q);
        return out;
    }

    /** Scales node k's channel to `share` of its water (width law), at least DIST_MIN_HW. */
    private void narrow(int k, double share) {
        if (share >= 1) return;
        halfWidth[k] = (float) Math.max(DIST_MIN_HW, halfWidth[k] * StrictMath.pow(share, p.widthExp));
        depth[k] = (float) depthForWidth(2 * halfWidth[k]);
    }

    /**
     * The tests of computeBraids for lane c (half width hw): 0, or the
     * braidStats index of the failure (3 lake water near, 4 ground too high,
     * 5 another channel near). Courses from index `own` on are this braid's
     * own lanes: no test against them.
     */
    private int braidFits(double[] c, double hw, BaseHeight base, java.util.List<double[]> courses, java.util.List<double[]> halfWidths, int own) {
        int m = c.length / 2 - 1;
        for (int j = 0; j <= m; j++) {
            if (lakeWaterDistance(c[2 * j], c[2 * j + 1]) < hw + DIST_CLEAR) return 3;
            if (base != null && base.at(c[2 * j], c[2 * j + 1]) > BRAID_MAX_H) return 4;
        }
        for (int s = 0; s < own; s++) {
            double[] o = courses.get(s), ow = halfWidths.get(s);
            double owMax = 0;
            for (double v : ow) owMax = Math.max(owMax, v);
            for (int j = 0; j <= m; j += 2) {
                if (courseDistance(o, c[2 * j], c[2 * j + 1]) < owMax + hw + DIST_CLEAR) return 5;
            }
        }
        return 0;
    }

    /** Counters of computeBraids (tools): lanes proposed, no fork, parent not made, lake near, ground high, channel near, made, dropped (no way to the sea). */
    public final int[] braidStats = new int[8];
    /** Side channels (index in the accepted list) that are braid lanes: no distributary banks. */
    private final java.util.BitSet braidSides = new java.util.BitSet();

    /** True if side channel piece s is a lane of a tide delta's braid (computeBraids). */
    public boolean braidPiece(int s) {
        return braidSides.get(splits.channel[s]);
    }

    /** The tests of computeDistributaries for course c (half width hw) leaving the river at node fork: 0 or the failed test (distStats index). */
    private int distributaryFits(double[] c, double hw, int fork, java.util.List<double[]> courses, java.util.List<double[]> halfWidths) {
        int m = c.length / 2 - 1;
        double forkZone = 2 * halfWidth[fork] + hw + 6;                         // where it leaves the river: they overlap
        double x0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, z0 = Double.MAX_VALUE, z1 = -Double.MAX_VALUE;
        for (int j = 0; j <= m; j++) {
            x0 = Math.min(x0, c[2 * j]); x1 = Math.max(x1, c[2 * j]); z0 = Math.min(z0, c[2 * j + 1]); z1 = Math.max(z1, c[2 * j + 1]);
            if (lakeWaterDistance(c[2 * j], c[2 * j + 1]) < hw + DIST_CLEAR) return 5;
        }
        // The river it leaves: its nodes from the fork down to the sea.
        java.util.HashSet<Integer> own = new java.util.HashSet<>();
        for (int k = fork, s = 0; k >= 0 && !flow.isOcean(k) && s < 64; k = flow.receiver[k], s++) own.add(k);
        double pad = 1.6 * maxHalfWidth + hw + DIST_CLEAR + 2 * cellSize;
        int i0 = Math.max(0, (int) Math.floor((x0 - pad) / cellSize)), i1 = Math.min(w - 1, (int) Math.floor((x1 + pad) / cellSize));
        int j0 = Math.max(0, (int) Math.floor((z0 - pad) / cellSize)), j1 = Math.min(h - 1, (int) Math.floor((z1 + pad) / cellSize));
        for (int nj = j0; nj <= j1; nj++) {
            for (int ni = i0; ni <= i1; ni++) {
                int e = nj * w + ni;
                if (!hasEdge(e)) continue;
                int r = flow.receiver[e];
                // The river it leaves: down from the fork, or as big (its reach
                // above the fork); there only no overlap, past twice the fork zone.
                boolean mine = own.contains(e) || r == fork || flow.discharge[e] >= 0.5 * flow.discharge[fork];
                double wide = (flow.isOcean(r) ? 1.6 : 1.15) * Math.max(halfWidth[e], halfWidth[r]);
                for (int j = 0; j <= m; j++) {
                    double x = c[2 * j], z = c[2 * j + 1];
                    if (Math.hypot(x - px[fork], z - pz[fork]) < (mine ? 2 : 1) * forkZone) continue;
                    if (centreLineDistance(e, x, z) < wide + hw + (mine ? 1.0 : DIST_CLEAR)) return mine ? 6 : 7;
                }
            }
        }
        for (int s = 0; s < courses.size(); s++) {
            double[] o = courses.get(s), ow = halfWidths.get(s);
            double owMax = 0;
            for (double v : ow) owMax = Math.max(owMax, v);
            boolean sameFork = o[0] == px[fork] && o[1] == pz[fork];           // a sister distributary: they part at the fork
            for (int j = 0; j <= m; j++) {
                if (sameFork && Math.hypot(c[2 * j] - px[fork], c[2 * j + 1] - pz[fork]) < forkZone + owMax) continue;
                if (courseDistance(o, c[2 * j], c[2 * j + 1]) < owMax + hw + DIST_CLEAR) return 8;
            }
        }
        return 0;
    }

    /**
     * Counters of computeDistributaries (tools): proposed, no river near the
     * start, fork not at the sea's level, too short, into the sea early, lake
     * water near, the river it leaves too near, another river too near,
     * another side channel too near, made.
     */
    public final int[] distStats = new int[10];

    /**
     * Packs the accepted side channels into pieces (see Splits): each step
     * gets a piece of its own (from up points before it to down points after
     * it, so it lies well inside, as a river step lies inside its edge); the
     * stretches between are cut every SIDE_PIECE_SEGS segments.
     */
    private Splits packSplits(float[] scale, java.util.List<SideChannel> sides, int splitChannels, int oxbowChannels, int[] stats, int[] oxStats) {
        java.util.ArrayList<int[]> ranges = new java.util.ArrayList<>();   // channel, first point, last point, step index or -1
        for (int ch = 0; ch < sides.size(); ch++) {
            SideChannel sc = sides.get(ch);
            int m = sc.course().length / 2 - 1, from = 0;
            for (int i = 0; i < sc.stepAt().length; i++) {
                int j0 = sc.stepAt()[i] - sc.up(), j1 = sc.stepAt()[i] + sc.down();
                for (int p0 = from; p0 < j0; p0 += SIDE_PIECE_SEGS) ranges.add(new int[] {ch, p0, Math.min(j0, p0 + SIDE_PIECE_SEGS), -1});
                ranges.add(new int[] {ch, j0, j1, i});
                from = j1;
            }
            for (int p0 = from; p0 < m; p0 += SIDE_PIECE_SEGS) ranges.add(new int[] {ch, p0, Math.min(m, p0 + SIDE_PIECE_SEGS), -1});
        }
        int pieces = ranges.size(), points = 0;
        for (int[] rg : ranges) points += rg[2] - rg[1] + 1;
        int[] start = new int[pieces], count = new int[pieces], levelA = new int[pieces], levelB = new int[pieces];
        int[] nodeA = new int[pieces], nodeB = new int[pieces], channel = new int[pieces];
        float[] x = new float[points], z = new float[points], t = new float[points];
        float[] len = new float[pieces], wa = new float[pieces], wb = new float[pieces], box = new float[4 * pieces];
        float[] stepT = new float[pieces], apexX = new float[pieces], apexZ = new float[pieces];
        java.util.BitSet near = new java.util.BitSet(w * h);
        int o = 0;
        for (int s = 0; s < pieces; s++) {
            int[] rg = ranges.get(s);
            SideChannel sc = sides.get(rg[0]);
            double[] c = sc.course();
            int p0 = rg[1], p1 = rg[2], step = rg[3];
            start[s] = o;
            count[s] = p1 - p0 + 1;
            levelA[s] = sc.level()[p0];
            levelB[s] = step >= 0 ? sc.stepLevel()[step] : sc.level()[p0];
            nodeA[s] = sc.a();
            nodeB[s] = sc.b();
            channel[s] = rg[0];
            wa[s] = (float) sc.hw()[p0];
            wb[s] = (float) sc.hw()[p1];
            double l = 0, atStep = 0, bx0 = Double.MAX_VALUE, bx1 = -Double.MAX_VALUE, bz0 = Double.MAX_VALUE, bz1 = -Double.MAX_VALUE;
            for (int j = p0; j <= p1; j++) {
                if (j > p0) l += Math.hypot(c[2 * j] - c[2 * j - 2], c[2 * j + 1] - c[2 * j - 1]);
                if (step >= 0 && j == sc.stepAt()[step]) atStep = l;
                x[o + j - p0] = (float) c[2 * j];
                z[o + j - p0] = (float) c[2 * j + 1];
                t[o + j - p0] = (float) l;
                bx0 = Math.min(bx0, c[2 * j]); bx1 = Math.max(bx1, c[2 * j]);
                bz0 = Math.min(bz0, c[2 * j + 1]); bz1 = Math.max(bz1, c[2 * j + 1]);
            }
            l = Math.max(1e-6, l);
            for (int j = 0; j < count[s]; j++) t[o + j] = (float) (t[o + j] / l);
            t[o + count[s] - 1] = 1f;
            len[s] = (float) l;
            stepT[s] = step >= 0 ? (float) (atStep / l) : -1f;
            if (step >= 0) {
                apexX[s] = (float) c[2 * sc.stepAt()[step]];
                apexZ[s] = (float) c[2 * sc.stepAt()[step] + 1];
            }
            box[4 * s] = (float) bx0; box[4 * s + 1] = (float) bz0; box[4 * s + 2] = (float) bx1; box[4 * s + 3] = (float) bz1;
            double pad = Math.max(wa[s], wb[s]) + 4;
            int i0 = Math.max(0, (int) Math.floor((bx0 - pad) / cellSize)), i1 = Math.min(w - 1, (int) Math.floor((bx1 + pad) / cellSize));
            int j0 = Math.max(0, (int) Math.floor((bz0 - pad) / cellSize)), j1 = Math.min(h - 1, (int) Math.floor((bz1 + pad) / cellSize));
            for (int nj = j0; nj <= j1; nj++) near.set(nj * w + i0, nj * w + i1 + 1);
            o += count[s];
        }
        return new Splits(scale, splitChannels, oxbowChannels, channel, pieces, start, count, levelA, levelB, nodeA, nodeB,
            x, z, t, len, wa, wb, stepT, apexX, apexZ, box, near, stats, oxStats);
    }

    /** Number of side channels (rivers split around an island). */
    public int sideChannels() {
        return splits.channels;
    }

    /** Number of oxbow lakes (see computeOxbows). */
    public int oxbowLakes() {
        return splits.oxbows;
    }

    /** True if side channel piece s is part of an oxbow lake, not of a split river's side channel. */
    public boolean oxbowPiece(int s) {
        return splits.channel[s] >= splits.channels && splits.channel[s] < splits.channels + splits.oxbows;
    }

    /** True if side channel piece s is a delta distributary (computeDistributaries). */
    public boolean distributaryPiece(int s) {
        return splits.channel[s] >= splits.channels + splits.oxbows;
    }

    /** Number of delta distributaries. */
    public int distributaries() {
        int last = -1, count = 0;
        for (int s = 0; s < splits.pieces; s++) {
            if (distributaryPiece(s) && splits.channel[s] != last) { count++; last = splits.channel[s]; }
        }
        return count;
    }

    /** The channel piece s belongs to: 0 .. sideChannels() - 1 for side channels, then the oxbow lakes. */
    public int sideChannelOf(int s) {
        return splits.channel[s];
    }

    /** The counters of computeOxbows (see OXBOW_TRIED); a copy. */
    public int[] oxbowStats() {
        return splits.oxStats.clone();
    }

    /** Number of side channel pieces; each is one Edge (see sideEdge). */
    public int sidePieces() {
        return splits.pieces;
    }

    /** True if side channel piece s, widened by margin plus its half width, overlaps the grid-local box [x0, x1] x [z0, z1]. */
    public boolean sidePieceNear(int s, double x0, double z0, double x1, double z1, double margin) {
        float[] b = splits.box;
        double r = margin + Math.max(splits.wa[s], splits.wb[s]);
        return b[4 * s] - r <= x1 && b[4 * s + 2] + r >= x0 && b[4 * s + 1] - r <= z1 && b[4 * s + 3] + r >= z0;
    }

    /** True if grid-local (lx, lz) may lie in or right beside a side channel (a cheap test before looking at the pieces). */
    public boolean nearSideChannel(double lx, double lz) {
        if (splits.pieces == 0) return false;
        int i = (int) Math.floor(lx / cellSize), j = (int) Math.floor(lz / cellSize);
        return i >= 0 && j >= 0 && i < w && j < h && splits.near.get(j * w + i);
    }

    /** Centre line of side channel piece s as x0, z0, x1, z1, ... (blocks from the grid origin), for maps and tools. */
    public double[] sidePiecePoints(int s) {
        int o = splits.start[s], cnt = splits.count[s];
        double[] out = new double[2 * cnt];
        for (int i = 0; i < cnt; i++) {
            out[2 * i] = splits.x[o + i];
            out[2 * i + 1] = splits.z[o + i];
        }
        return out;
    }

    /** Larger half width of side channel piece s. */
    public double sideHalfWidth(int s) {
        return Math.max(splits.wa[s], splits.wb[s]);
    }

    /** Distance (blocks) from grid-local (x, z) to the centre line of side channel piece s. */
    public double sideCentreLineDistance(int s, double x, double z) {
        int o = splits.start[s], cnt = splits.count[s];
        float[] xs = splits.x, zs = splits.z;
        double best = Double.MAX_VALUE;
        for (int i = o; i < o + cnt - 1; i++) {
            double x0 = xs[i], z0 = zs[i], dx = xs[i + 1] - x0, dz = zs[i + 1] - z0, l2 = dx * dx + dz * dz;
            double f = l2 > 0 ? ((x - x0) * dx + (z - z0) * dz) / l2 : 0;
            f = f < 0 ? 0 : (f > 1 ? 1 : f);
            double ex = x - (x0 + dx * f), ez = z - (z0 + dz * f);
            best = Math.min(best, ex * ex + ez * ez);
        }
        return Math.sqrt(best);
    }

    /**
     * Fills e with side channel piece s: a channel at one still level, or
     * stepping down once (the same step shape as a river edge's, see Edge:
     * a quadrant with its apex on the centre line, oriented by the piece's
     * straight start-to-end line, flowing water below a 1-block step), so the
     * rasterizer shapes its water, bed, banks and valley like any river edge's.
     */
    public void sideEdge(int s, Edge e) {
        e.free = false;                                    // side channels keep the quadrant (the Edge is reused scratch)
        Splits sp = splits;
        int o = sp.start[s], cnt = sp.count[s];
        e.distributary = distributaryPiece(s) && !braidPiece(s);          // (a braid's lanes cut land: no banks)
        e.braidChannel = braidPiece(s) ? sp.channel[s] : -1;
        if (e.distributary) {
            int last = s;                                  // the channel's last piece: its end is the channel's end
            while (last + 1 < sp.pieces && sp.channel[last + 1] == sp.channel[s]) last++;
            int end = sp.start[last] + sp.count[last] - 1;
            e.endX = sp.x[end];
            e.endZ = sp.z[end];
            double ddx = sp.x[end] - sp.x[end - 1], ddz = sp.z[end] - sp.z[end - 1], dl = Math.max(1e-9, Math.hypot(ddx, ddz));
            e.endDX = ddx / dl;
            e.endDZ = ddz / dl;
        }
        e.a = sp.nodeA[s];
        e.b = sp.nodeB[s];
        e.ax = sp.x[o];
        e.az = sp.z[o];
        e.bx = sp.x[o + cnt - 1];
        e.bz = sp.z[o + cnt - 1];
        e.ex = e.bx - e.ax;
        e.ez = e.bz - e.az;
        e.len2 = Math.max(1e-9, e.ex * e.ex + e.ez * e.ez);
        e.alongX = Math.abs(e.ex) >= Math.abs(e.ez);
        e.wa = sp.wa[s];
        e.wb = sp.wb[s];
        e.da = depthForWidth(2 * e.wa);
        e.db = depthForWidth(2 * e.wb);
        // Step shape, as in edge().
        e.sx = e.ex >= 0 ? 1 : -1;
        e.sz = e.ez >= 0 ? 1 : -1;
        double adx = Math.abs(e.ex), adz = Math.abs(e.ez);
        double reach = Math.max(e.wa, e.wb) + 3;
        double rx = adx / Math.max(adz, 1e-6), rz = adz / Math.max(adx, 1e-6);
        e.offX = rz > 1 ? reach * Math.min(2, rz - 1) : 0;
        e.offZ = rx > 1 ? reach * Math.min(2, rx - 1) : 0;
        double alongCentre = (e.offX < reach ? adx : 0) + (e.offZ < reach ? adz : 0);
        e.la = sp.level[s];
        e.lb = sp.levelB[s];
        e.slope = Math.max(0, e.la - e.lb) / Math.max(1.0, sp.len[s]);   // (side channels: their own drop only)
        e.speedA = e.speedB = e.speed();
        e.stepT = sp.stepT;
        e.stepLevel = sp.levelB;
        e.stepOff = s;
        e.lips = sp.stepT[s] >= 0 ? 1 : 0;
        e.reach = Math.max(1, Math.min(7, p.maxRamp + 1));
        e.lastReach = e.lips == 0 ? e.reach
            : (int) Math.max(1, Math.min(e.reach, Math.floor(alongCentre * (1.0 - sp.stepT[s])) - 1));
        if (e.lips > 0) {
            e.apexX[0] = sp.apexX[s];
            e.apexZ[0] = sp.apexZ[s];
        }
        e.cX = sp.x;
        e.cZ = sp.z;
        e.cT = sp.t;
        e.cOff = o;
        e.cCnt = cnt;
        e.arcLen = sp.len[s];
        double r = Math.max(e.wa, e.wb) + p.valleyRadius + 2;
        e.minX = sp.box[4 * s] - r;
        e.minZ = sp.box[4 * s + 1] - r;
        e.maxX = sp.box[4 * s + 2] + r;
        e.maxZ = sp.box[4 * s + 3] + r;
    }
}
