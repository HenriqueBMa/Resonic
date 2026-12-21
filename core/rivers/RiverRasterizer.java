package core.rivers;

import static core.util.Noise.smoothstep;

import core.util.Hash;
import core.util.Noise;
import java.util.ArrayList;

/**
 * Turns a {@link RiverNetwork} plus a {@link TerrainSource} into final block
 * columns: ground height and water height for every (x, z).
 *
 * Everything before the seal pass is a pure function of the column's own
 * coordinates. The seal pass reads a 2-cell neighbourhood of that pure
 * function. Hence a column's result never depends on which rectangle it was
 * requested in: chunk borders are seamless by construction. RiverDemo checks
 * this by brute force.
 *
 * Instances are immutable and thread-safe; rasterize() allocates its own
 * scratch arrays.
 */
public final class RiverRasterizer {
    private static final int MARGIN = 2; // required by SealPass
    /** Junctions followed past edges without steps (see step 2b'). */
    static final int JUNCTION_HOPS = 4;
    static final double JUNCTION_REACH = 1.5;
    /** Blend of braid lanes' distances (step 1b): blocks; land between two lanes narrower than about half this goes. */
    static final double BRAID_ROUND = 10.0;

    /**
     * Stony banks (the user, 2026-12-20: "stone banks to rivers and their split islands, ones made of gravel,
     * stone and cobblestone in place of dirt/sand type blocks, this would extend only a few blocks"). Fast water
     * carries sand and soil off and leaves gravel and stones; slow water drops its sand and mud. So a bank is
     * stony by how fast its river runs (Edge.speed: slope and depth, Manning's rule), more so on the outside of
     * a bend, which the current cuts (its inside, the point bar, stays sandy). Rivers at the sea's level
     * (deltas, tidal reaches) never are. Patchy (STONY_WAVE noise), reaching up to STONY_REACH blocks from the
     * water and STONY_BED into it (its bed's edge: the split islands' shores too, which are banks of their
     * channels). Small rivers' banks reach no further than about their own width (STONY_REACH_W; the user,
     * 2026-12-20: "small creeks and rivers are making stone banks that go too far out").
     *
     * Value (ColumnPatch.stony): how stony, 0 .. 100, continuous everywhere so a stony stretch fades out instead
     * of stopping ("if there is a deep stony bank, it should slowly decrease back to 0"): the speed blends from
     * edge to edge (Edge.speedAt), the patches' noise is smooth, and it falls off with the distance from the
     * water out to the reach. The mod lays 2 blocks of stones where it is high, 1 lower, and in the fringe
     * fewer and fewer columns of them.
     */
    static final double STONY_SPEED_LO = 0.3, STONY_SPEED_HI = 0.75, STONY_BEND = 0.35, STONY_BEND_FULL = 0.04;
    static final double STONY_REACH = 4.0, STONY_REACH_W = 1.0, STONY_BED = 3.0, STONY_WAVE = 18.0;

    private byte stonyBank(RiverNetwork.Edge e, double score, double bend, double t, double hw, double wx, double wz) {
        double reach = Math.min(STONY_REACH, 0.5 + STONY_REACH_W * hw), bed = Math.min(STONY_BED, Math.max(1, hw));
        if (score >= reach || score <= -bed || seaLevelWater(e) || e.distributary) return 0;
        double outside = Math.max(0, Math.min(1, -bend / STONY_BEND_FULL));
        double s = smoothstep(STONY_SPEED_LO, STONY_SPEED_HI, e.speedAt(t) + STONY_BEND * outside);
        if (s <= 0) return 0;
        double n = Noise.fbm(net.seed ^ 0x53544F4EL, wx / STONY_WAVE, wz / STONY_WAVE, 2);
        double patch = smoothstep(-0.45, 0.25, n);
        double across = score >= 0 ? 1 - smoothstep(0.3 * reach, reach, score) : 1 - smoothstep(0.5 * bed, bed, -score);
        return (byte) (int) Math.round(100 * s * patch * across);
    }

    /** Water at the sea's level all along edge e (step 1b). */
    private static boolean seaLevelWater(RiverNetwork.Edge e) {
        return e.la <= 0 && e.lb <= 0;
    }

    private final RiverNetwork net;
    private final TerrainSource terrain;
    private final RiverParams p;
    /** World block coordinates of the grid origin (the corner of node 0,0). */
    private final double originX, originZ;

    public RiverRasterizer(RiverNetwork net, TerrainSource terrain, RiverParams p, double originX, double originZ) {
        this.net = net;
        this.terrain = terrain;
        this.p = p;
        this.originX = originX;
        this.originZ = originZ;
    }

    /** Final columns for blocks [x0, x0+w) x [z0, z0+h). */
    public ColumnPatch rasterize(int x0, int z0, int w, int h) {
        return rasterize(x0, z0, w, h, null);
    }

    /**
     * As {@link #rasterize(int, int, int, int)}; if raised is not null (size
     * w * h) it receives, for diagnostics, how many blocks each dry column away
     * from lakes ended up ABOVE its natural terrain (before any carving):
     * the amount levees and bank rules built up. 0 for everything else.
     */
    public ColumnPatch rasterize(int x0, int z0, int w, int h, int[] raised) {
        int W = w + 2 * MARGIN, H = h + 2 * MARGIN;
        int bx0 = x0 - MARGIN, bz0 = z0 - MARGIN;
        int[] ground = new int[W * H];
        int[] pool = new int[W * H], top = new int[W * H], flowLv = new int[W * H];
        int[] flags = new int[W * H];
        int[] sealBottom = new int[W * H];
        int[] grottoLo = new int[W * H], grottoHi = new int[W * H];
        byte[] overhang = new byte[W * H];
        byte[] waterDist = new byte[W * H];
        byte[] stony = new byte[W * H];
        int[] natural = raised == null ? null : new int[W * H];
        float[][] headReq = new float[W * H][];                       // step 5c': see ColumnPatch.heads

        ArrayList<RiverNetwork.Edge> edges = collectEdges(bx0 - originX, bz0 - originZ, W, H);
        int ne = edges.size();
        double[] score = new double[ne];
        int[] etop = new int[ne], epool = new int[ne], eflow = new int[ne];
        double[] ecarve = new double[ne], ed = new double[ne], ehw = new double[ne], edepth = new double[ne], estep = new double[ne];
        double[] ebend = new double[ne];                    // signed curvature at the column's projection, times its side (+: inside of the bend)
        double[] et = new double[ne];                              // this column's projection on each edge (Edge.projT)
        // Falls into the sea: the lip (the apex of the last step, on the curve)
        // and the stream's direction there, {x, z, dx, dz} grid-local, per edge;
        // null for other edges. The pool and the grotto (steps 5b, 5c) are laid
        // out in this frame: the edge's own projection clamps at its ends, and a
        // lip a few blocks from the edge's start put every column behind that
        // start at the same "along", which cut the pool under the river upstream
        // and opened pockets of grotto in the ground beside it (seed 0 at -3286
        // 747).
        double[][] lipFrame = new double[ne][];
        // Inland falls (the user, 2026-11-20: the fall at -2019 -1161, a step of
        // 12 blocks, should get "the same inward mechanic", and "a small sweet
        // water lake at its feet"): the tallest step of INLAND_FALL_MIN+ blocks
        // of an edge not falling into the sea, {x, z, dx, dz, lower level, drop}.
        // Edges near their mouth (step 5: carved ground beside them at the sea's
        // level becomes sea): the sea within MOUTH_EDGES nodes downstream of B.
        boolean[] nearMouth = new boolean[ne];
        double[] tsCove = new double[3];
        RiverNetwork.Edge up = new RiverNetwork.Edge();
        for (int k = 0; k < ne; k++) {
            int c = edges.get(k).b;
            for (int s = 0; s < MOUTH_EDGES && c >= 0 && !nearMouth[k]; s++) {
                if (net.flow.isOcean(c)) nearMouth[k] = true;
                else c = net.flow.receiver[c];
            }
            // Only where the river fell to the sea's level (its last step down to it at
            // least FALL_MIN_HEAD): a lowland creek easing down 1 block at a time had the
            // ground of its valley drowned beside it, strips of sea 100 blocks up from
            // the coast with the creek running a block or two over them (the user,
            // 2026-12-19, seed 8103489520678598955 at -2931 -536).
            if (nearMouth[k] && edges.get(k).lb <= 0 && mouthHead(edges.get(k), up) < FALL_MIN_HEAD) nearMouth[k] = false;
        }
        double[][] inFall = new double[ne][];
        fallFrames(edges, lipFrame, inFall);
        double[] ts = new double[3];
        LakeMix mix = new LakeMix();
        // Lakes whose carved shores reach this rectangle (see step 4).
        ArrayList<Integer> shoreLakes = new ArrayList<>();
        ArrayList<ShoreField> shores = shoreFieldsNear(bx0, bz0, W, H, shoreLakes);
        double[] shoreDist = new double[shores.size()];
        java.util.List<DLake> ponds = depressionLakesNear(bx0, bz0, W, H);
        double[] liftLevel = new double[ne + shores.size() + ponds.size() + 2], liftW = new double[liftLevel.length], liftS = new double[liftLevel.length];

        for (int cz = 0; cz < H; cz++) {
            for (int cx = 0; cx < W; cx++) {
                int c = cz * W + cx;
                double wx = bx0 + cx + 0.5, wz = bz0 + cz + 0.5;   // column centre, world
                double lx = wx - originX, lz = wz - originZ;       // column centre, grid-local

                // ---- 1. rivers: distance to every nearby edge ------------------
                // score = distance to the water edge (negative inside the channel).
                double minScore = Double.MAX_VALUE;
                int best = -1;
                double bestD = 0, bestW = 1, bestDepth = 1;
                for (int k = 0; k < ne; k++) {
                    RiverNetwork.Edge e = edges.get(k);
                    if (lx < e.minX || lx > e.maxX || lz < e.minZ || lz > e.maxZ) {
                        score[k] = Double.MAX_VALUE;
                        continue;
                    }
                    double d = e.project(lx, lz);         // distance to the curved centre line
                    double t = e.projT;
                    double hw = e.wa + (e.wb - e.wa) * t;
                    score[k] = d - hw;
                    ed[k] = d;
                    ebend[k] = e.projSide * e.projBend;
                    et[k] = t;
                    ehw[k] = hw;
                    edepth[k] = e.da + (e.db - e.da) * t;
                    double sd = Double.MAX_VALUE;                                  // along the river to its nearest step
                    for (int s = 0; s < e.lips; s++) sd = Math.min(sd, Math.abs(t - e.stepT(s)) * e.arcLen);
                    estep[k] = sd;
                    epool[k] = e.levelAt(lx, lz);         // still level: shapes bed and banks
                    ecarve[k] = e.carveLevel(t);          // the same, smoothed along the river: shapes the valley walls
                    etop[k] = e.lastTop;                  // surface, higher under a step's flowing water
                    eflow[k] = e.lastFlow;
                    if (score[k] < minScore) {
                        minScore = score[k];
                        best = k;
                    }
                }
                // ---- 1b. rounded islands among braid lanes ---------------------
                // Where two different waters at the sea's level are both near, one
                // at least a braid lane (a tide delta's net), their distances blend
                // in a smooth minimum (BRAID_ROUND): the land between them no longer
                // ends in a point where their banks meet, but in a curve (the user,
                // 2026-12-20: island corners "too sharply cut, round them up a bit",
                // then "they dont seem rounded enough, im seeing many pointy ends").
                if (best >= 0 && minScore < BRAID_ROUND && seaLevelWater(edges.get(best))) {
                    RiverNetwork.Edge eb = edges.get(best);
                    double other = Double.MAX_VALUE;
                    for (int k = 0; k < ne; k++) {
                        if (k == best || score[k] >= other || score[k] >= minScore + BRAID_ROUND) continue;
                        RiverNetwork.Edge ek = edges.get(k);
                        if (ek.braidChannel == eb.braidChannel || (ek.braidChannel < 0 && eb.braidChannel < 0) || !seaLevelWater(ek)) continue;
                        other = score[k];
                    }
                    if (other < Double.MAX_VALUE) {
                        double hb = Math.max(0, BRAID_ROUND - (other - minScore)) / BRAID_ROUND;
                        score[best] = minScore - hb * hb * BRAID_ROUND / 4;
                        minScore = score[best];
                    }
                }

                // ---- 2. lakes: which lakes own the 4 surrounding nodes ---------
                lakesAround(lx, lz, mix);
                int lakeA = mix.a, lakeB = mix.b;
                double mA = mix.ma, mB = mix.mb;
                for (int q = 0; q < shores.size(); q++) {
                    ShoreField f = shores.get(q);
                    shoreDist[q] = f.outAt(wx, wz) - 0.5 * f.res();      // the shore lies between the samples
                }

                // ---- 2b. river edges wobble (RIVER_EDGE_WOBBLE) ----------------
                // Every channel's half width moves in and out by the same noise
                // field, so all that is measured from the water's edge (bed,
                // banks, levees, valley walls, lifts) follows the moved edge.
                if (best >= 0 && minScore < p.valleyRadius + RIVER_EDGE_WOBBLE) {
                    double fade = riverEdgeFade(score, epool, estep, ehw, best, ne) * (1.0 - Math.min(1.0, (mA + mB) / 0.15));
                    for (int q = 0; q < shores.size() && fade > 0; q++) fade *= smoothstep(RIVER_EDGE_CLEAR, RIVER_EDGE_CLEAR + 4, shoreDist[q]);
                    if (fade > 0) {
                        double n = fade * Noise.fbm(net.seed ^ 0x45444745L, wx / RIVER_EDGE_WAVELENGTH, wz / RIVER_EDGE_WAVELENGTH, 2);
                        minScore = Double.MAX_VALUE;
                        for (int k = 0; k < ne; k++) {
                            if (score[k] == Double.MAX_VALUE) continue;
                            double out = Math.min(RIVER_EDGE_WOBBLE, RIVER_EDGE_SHARE * ehw[k]) * n;
                            score[k] -= out;
                            ehw[k] += out;
                            if (score[k] < minScore) {
                                minScore = score[k];
                                best = k;
                            }
                        }
                    }
                }
                if (best >= 0) {
                    bestD = ed[best];
                    bestW = ehw[best];
                    bestDepth = edepth[best];
                    // ---- 2b'. a step just past a junction is the downstream edge's ---
                    // On a wide river the edge into node B and the edge out of it
                    // overlap round B, and each column took the level of the nearer
                    // centre line: where the edge out of B steps down right after
                    // it, the step ran along the jagged line between the two, and
                    // SealPass turned every corner of it into a rock column standing
                    // in the river (the user, 2026-12-05, seed -6973425241952139483 at
                    // 9044 65 2965: "when a big river makes a drop, it is leaving
                    // pillars of terrain in the middle of it"). A column whose edge is
                    // at the level the next edge starts at takes that edge's level, so
                    // the step follows the next edge's own (axis-aligned) step lines.
                    // Down the edges from best's end while they keep its level (no step of
                    // their own), up to JUNCTION_HOPS such pass-through edges; only in the
                    // water (banks keep the higher level), so the step's line ends at the
                    // river's own banks. An edge that lowers the level costs no hop: the
                    // edge upstream of it had one hop more to go than the edge itself, ran
                    // out one short and stayed a block higher, and the line between the two
                    // was a diagonal of rock columns (the user, 2026-12-05, seed
                    // -6808934071021384103 at 3293 69 -4470: "there is still a thin line of
                    // pillars cutting the big river"). The step's zone reaches far to the
                    // sides, so it is taken only in a square round the start of that edge
                    // (JUNCTION_REACH times both half widths): square, so where it ends the
                    // step runs along x or z, not along a diagonal.
                    // The same at the junction itself: near the start of an edge
                    // whose first step is right after a junction, its quadrant's arm
                    // along the river cut into the wide water there and met the
                    // upstream edges' water in a corner (a rock column again). In
                    // the square round its start the water is lower only past the
                    // step's line across the river.
                    RiverNetwork.Edge eb = edges.get(best);
                    if (eb.lips > 0 && score[best] < 0.5 && epool[best] < eb.la) {
                        double reach = JUNCTION_REACH * 2 * eb.wa + 2;
                        boolean past = eb.alongX ? (lx - eb.apexX[0]) * eb.sx >= eb.offX : (lz - eb.apexZ[0]) * eb.sz >= eb.offZ;
                        if (!past && Math.abs(lx - eb.ax) <= reach && Math.abs(lz - eb.az) <= reach) {
                            boolean fed = false;
                            for (int k = 0; k < ne && !fed; k++) fed = k != best && edges.get(k).b == eb.a && edges.get(k).lb == eb.la;
                            if (fed) {
                                epool[best] = eb.la;
                                etop[best] = eb.la;
                                eflow[best] = 0;
                            }
                        }
                    }
                    int node = edges.get(best).b;
                    for (int hop = 0; hop < JUNCTION_HOPS && node >= 0; ) {
                        int next = -1;
                        boolean lowered = false;
                        for (int k = 0; k < ne; k++) {
                            if (k == best || score[k] == Double.MAX_VALUE) continue;
                            RiverNetwork.Edge ek = edges.get(k);
                            if (ek.a != node || ek.la != epool[best]) continue;
                            // The square's size from the two edges' own widths where they
                            // meet (the wobbled width moved its side by a block from column
                            // to column: a jog in the step line, and a rock column in the
                            // river at it; the user, 2026-12-10, seed 0 at 7635 596 / 599).
                            // And only past the step's line ACROSS the river (its quadrant's
                            // arm on the river's main axis): the other arm runs along the
                            // river, and where the square's side met it in the water, the
                            // lower water had a corner with the upper water on two sides,
                            // which only a rock can hold.
                            double reach = JUNCTION_REACH * (edges.get(best).wb + ek.wa) + 2;
                            boolean past = ek.lips == 0 || (ek.alongX ? (lx - ek.apexX[0]) * ek.sx >= ek.offX : (lz - ek.apexZ[0]) * ek.sz >= ek.offZ);
                            if (epool[k] < epool[best] && score[best] < 0.5 && past
                                    && Math.abs(lx - ek.ax) <= reach && Math.abs(lz - ek.az) <= reach) {
                                epool[best] = epool[k];
                                etop[best] = etop[k];
                                eflow[best] = eflow[k];
                                next = epool[k] == ek.lb ? ek.b : -1;   // past all its steps: on down
                                lowered = true;
                                break;
                            }
                            if (ek.lips == 0) next = ek.b;
                        }
                        node = next;
                        if (!lowered) hop++;
                    }
                }

                // ---- 2c. past an inland fall's lip, the banks are the pool's ------
                // The step zones of Edge.levelAt are square, so ground beside the
                // pool, past the lip, still had the upper level: levees and valley
                // walls stood ready for water at the top of the fall all round the
                // pool (the user: "the river banks on the sides of the inland water
                // fall lake seem to go unecessarily far ... drag them back a lot").
                // Off the channel, past the lip, the level is the pool's.
                // And the river above the fall (this edge and the one flowing into
                // it) holds the ground past the lip only at the pool's level: its
                // lifts and levees reach FLOOR_REACH (28) blocks and kept the
                // ground round the pool up at the top of the fall (the user, again:
                // "the waterfall dirt banks have not been changed ... accelerate it
                // by a lot once the water has finished falling"). pastFall: that
                // level, pastA: the fall's upper node.
                int pastFall = SealPass.NONE, pastA = -1;
                for (int k = 0; k < ne; k++) {
                    double[] f = inFall[k];
                    if (f == null || score[k] >= FLOOR_REACH) continue;
                    double along = (lx - f[0]) * f[2] + (lz - f[1]) * f[3];
                    if (along < 0) continue;                                          // behind the lip
                    int P = (int) f[4];
                    if (along >= 1.0) { pastFall = P; pastA = edges.get(k).a; }
                    if (ed[k] <= ehw[k]) continue;
                    if (epool[k] > P) epool[k] = P;
                    if (ecarve[k] > P) ecarve[k] = P;
                }
                if (pastFall != SealPass.NONE) {
                    for (int k = 0; k < ne; k++) {
                        RiverNetwork.Edge e = edges.get(k);
                        if (score[k] == Double.MAX_VALUE || (e.a != pastA && e.b != pastA) || ed[k] <= ehw[k]) continue;
                        if (epool[k] > pastFall) epool[k] = pastFall;
                        if (ecarve[k] > pastFall) ecarve[k] = pastFall;
                    }
                }
                // Behind the lip, off to the side: the upper level holds the ground only within a wedge
                // round the river, FALL_WEDGE blocks wider each block up from the lip (beside the lip
                // itself only the channel and its bank), easing to the pool's level over FALL_EASE
                // past it. The square step zone held the upper reach's lift out to the side of the
                // fall and ended in a wall down to the ground beside the pool, 7 blocks high and
                // nowhere near the fall (the user, 2026-12-13, seed -8694511424486245155 at 978 -6187:
                // "river carving bringing height up should decrease as it approaches a fall").
                for (int k = 0; k < ne; k++) {
                    double[] f = inFall[k];
                    if (f == null || f[4] <= 0 || score[k] >= FLOOR_REACH) continue;    // (a fall to the sea's level: its own rules)
                    double along = (lx - f[0]) * f[2] + (lz - f[1]) * f[3];
                    if (along >= 0) continue;                                         // past the lip: 2c above
                    double side = Math.abs(-(lx - f[0]) * f[3] + (lz - f[1]) * f[2]) - f[6] - FALL_BANK;
                    double hold = -along * FALL_WEDGE;
                    if (side <= hold) continue;
                    double keep = 1 - smoothstep(hold, hold + FALL_EASE, side);
                    double P = f[4], U = P + f[5];
                    for (int j = 0; j < ne; j++) {                                    // the reach at the fall's top only
                        if (score[j] == Double.MAX_VALUE || ed[j] <= ehw[j] || ecarve[j] > U + 0.5) continue;
                        if (ecarve[j] > P) ecarve[j] = P + (ecarve[j] - P) * keep;
                        if (epool[j] > P) epool[j] = (int) Math.floor(P + (epool[j] - P) * keep);
                    }
                }

                // ---- 3. natural terrain, detail faded near water ---------------
                double fade = smoothstep(0, p.detailFadeRadius, minScore) * (1.0 - Math.min(1.0, 2.0 * (mA + mB)));
                terrain.sample(wx, wz, ts);
                double hNat = ts[TerrainSource.BASE] + ts[TerrainSource.DETAIL] * fade;
                // Lake shorelines wobble (shoreWobble): around lakes on rivers, and in
                // the box of a lake in a hollow (the one whose water holds the column,
                // else the first box holding it), as findLakes flooded it.
                if (lakeA >= 0) hNat += lakeWobble(lakeA, mA, lakeB, mB, hNat, wx, wz);
                else if (!ponds.isEmpty()) {
                    int px = (int) Math.floor(wx), pz = (int) Math.floor(wz);
                    DLake box = null;
                    for (DLake l : ponds) {
                        if (px < l.bx0() || pz < l.bz0() || px >= l.bx0() + l.bw() || pz >= l.bz0() + l.bh()) continue;
                        if (box == null || l.covers(px, pz)) box = l;
                        if (l.covers(px, pz)) break;
                    }
                    if (box != null) hNat = pondGround(hNat, box.level(), box.bx0(), box.bz0(), box.bw(), box.bh(), px, pz);
                }

                // ---- 4. valley walls and levees --------------------------------
                // A river may LOWER terrain into a valley (valleyHeight: its shape
                // varies over the world), and must RAISE terrain in a thin band
                // next to the channel so the bank is at least as high as the water.
                double reduce = 0, lowerMax = -Double.MAX_VALUE;
                double straight = valleyStraightness(wx, wz), size = valleyCarveSize(wx, wz);
                int bx = (int) Math.floor(wx), bz = (int) Math.floor(wz);
                // Lifts: near water (a river, a lake on a river, a lake in a
                // hollow), no valley carving, of a river or a lake, cuts the
                // ground below that water's level + LAKE_BANK: fully within
                // FLOOR_FLAT blocks of it, easing off to nothing at FLOOR_REACH
                // (liftWeight). Valleys are combined by taking the lowest, so a
                // lower reach's or a lower river's flat S-shaped floor (it reaches
                // far) ran on under higher water nearby, which then stood on its
                // 1.5-block bank above ground 2-3 blocks lower (Perched, scratch
                // tool; the user: "the river carves should not go down"). The
                // first fix, a floor falling 1 in 4 from each water, ended
                // abruptly where each water's reach ended (48 blocks, the edge of
                // a lake's distance box) and left cliffs there (user, seed
                // 5039418362292705149 at 803, -311: a lake in a hollow 50 blocks
                // off kept a rectangle of ground 6 blocks above the valley).
                // Each lift is continuous and gone within its water's reach. So
                // are those of the lakes on rivers holding the column (weighted by
                // their node weight; before, a hard "own level" rule).
                // And beyond FLOOR_FLAT each lift falls at least as fast as a
                // straight valley wall here (wall, see lifted): it holds the
                // ground beside its water, not a whole reach below it.
                double wall = p.bankSlope / size;
                int nl = 0;
                for (int k = 0; k < ne; k++) {
                    if (score[k] >= FLOOR_REACH) continue;               // (also: edges out of reach)
                    liftLevel[nl] = ecarve[k] + LAKE_BANK;
                    liftS[nl] = score[k];
                    liftW[nl++] = liftWeight(score[k]);
                }
                for (int q = 0; q < shores.size(); q++) {
                    if (shoreDist[q] >= FLOOR_REACH) continue;
                    liftLevel[nl] = net.lakeLevel[shoreLakes.get(q)] + LAKE_BANK;
                    liftS[nl] = shoreDist[q];
                    liftW[nl++] = liftWeight(shoreDist[q]);
                }
                for (DLake l : ponds) {
                    int d = l.distance(bx, bz);
                    if (d == Integer.MAX_VALUE || d - 0.5 >= FLOOR_REACH) continue;
                    liftLevel[nl] = l.level() + LAKE_BANK;
                    liftS[nl] = d - 0.5;
                    liftW[nl++] = liftWeight(d - 0.5);
                }
                if (lakeA >= 0) { liftLevel[nl] = net.lakeLevel[lakeA] + LAKE_BANK; liftS[nl] = 0; liftW[nl++] = smoothstep(0, 0.15, mA); }
                if (lakeB >= 0) { liftLevel[nl] = net.lakeLevel[lakeB] + LAKE_BANK; liftS[nl] = 0; liftW[nl++] = smoothstep(0, 0.15, mB); }
                // Below a waterfall into the sea (past its lip, near it) no bank
                // slope is built: the water there is the sea. Without this the
                // 1:1 slope round the stream above the fall (19 blocks up) filled
                // the plunge basin and the sea in front of the cliff, and cut the
                // fall off from the sea by a strip of ground (the user, seed 0 at
                // -2395 -1224).
                boolean belowFall = false, atMouth = false;
                for (int k = 0; k < ne; k++) {
                    if (score[k] >= FLOOR_REACH) continue;
                    // (atMouth: any edge reaching the sea's level, whatever level
                    // the column reads from it: beside the step's square zone the
                    // upper level, which left a straight line of carved ground at
                    // 0 standing in the new inlet; only low ground is touched.)
                    if (nearMouth[k] && edges.get(k).lb <= 0) atMouth = true;
                    if (epool[k] > 0) continue;
                    if (net.plunges(edges.get(k).a)) belowFall = true;
                }
                for (int k = 0; k < ne; k++) {
                    double s = score[k];
                    if (s <= 0 || s >= p.valleyRadius) continue;
                    int l = epool[k];
                    // Bank top level with the still water (first dry column is
                    // floor(l + 0.35) = l): sugar cane grows there. Flowing water
                    // laid on top of a pool below a step never spreads sideways,
                    // so it needs no bank of its own. The walls are carved from the
                    // smoothed level (Edge.carveLevel), never below the water beside
                    // them; the step lines themselves would cut straight ledges
                    // across the whole valley.
                    double r = hNat - valleyHeight(hNat, lifted(ecarve[k], liftLevel, liftW, liftS, nl, wall), s, straight, size);
                    if (r > reduce) reduce = r;      // max over edges: order-independent
                    if (l > 0 && !belowFall) {       // water at sea level needs no bank
                        // The bank, then a 1:1 slope, gone steeply past FLOOR_REACH
                        // (a hard end at valleyRadius could leave a step).
                        double lo = l + 0.3 - Math.max(0, s - p.leveeWidth) - 4 * Math.max(0, s - FLOOR_REACH);
                        // Pulled towards lower water the column belongs to, past this
                        // river's own banks (lowerPull: below a fall, the higher reach's
                        // 1:1 slope held the lower river's ground 23 blocks out).
                        lo += (lowerPull(lo, l + LAKE_BANK, s, liftLevel, liftW, liftS, nl) - lo) * smoothstep(FLOOR_FLAT, FLOOR_FLAT + PULL_IN, s);
                        if (lo > lowerMax) lowerMax = lo;
                    }
                }
                double riverReduce = reduce;                 // how far the rivers' valleys lowered this column
                // Lakes carve their shores the same way, from their own level
                // (LAKE_BANK above it, so the carved shore is dry ground flush
                // with the water): the water itself is never touched (nor another
                // lake's: its lift keeps the carving at or above its level there).
                for (int q = 0; q < shores.size(); q++) {
                    double s = shoreDist[q];
                    if (s >= p.valleyRadius) continue;
                    double base = lifted(net.lakeLevel[shoreLakes.get(q)] + LAKE_BANK, liftLevel, liftW, liftS, nl, wall);
                    double r = hNat - valleyHeight(hNat, base, Math.max(0, s), straight, size);
                    if (r > reduce) reduce = r;
                }
                // An embankment round a lake standing above the land beside it, so
                // the rim that holds its water does not end in a wall (the user:
                // lakes "create flat walls around them ... make the transitions
                // smoother"; then "the lake banks are still to squary", seed 0 at
                // 273 -833). A lake on a river is a set of nodes; inside it, dry
                // ground stays at its level (lakeRim, lakeFloor), so the rim ends
                // where the set ends, along the node grid: straight edges, square
                // corners. Outside the set the ground must stay at least at the
                // level minus LAKE_EMBANK_SLOPE per block from the rim, the rim taken
                // at a straight-line distance of one node from the nearest lake node
                // (round, not square) and wobbled by noise; out to LAKE_EMBANK_REACH.
                // Lowered by what the rivers' valleys took off the column
                // (riverReduce): measured from the water at first, it refilled a
                // river's valley below a fall to 38 over the water at 24 (seed 0 at
                // 275 -830).
                if (mA + mB == 0) {
                    double emb = lakeEmbankment(lx, lz, wx, wz, riverReduce, hNat - reduce, liftLevel, liftW, liftS, nl);
                    if (emb > lowerMax) lowerMax = emb;
                }
                for (DLake l : ponds) {
                    int d = l.distance(bx, bz);
                    if (d == 0 || d == Integer.MAX_VALUE) continue;      // its water, or out of reach
                    double s = d - 0.5;                                  // column centre to the water's edge
                    if (s >= p.valleyRadius) continue;
                    double r = hNat - valleyHeight(hNat, lifted(l.level() + LAKE_BANK, liftLevel, liftW, liftS, nl, wall), s, straight, size);
                    if (r > reduce) reduce = r;
                }
                double hgt = hNat - reduce;
                double carved = hNat - hgt;
                if (natural != null) natural[c] = (mA + mB > 0) ? Integer.MAX_VALUE : (int) Math.floor(hNat);   // before any carving

                // ---- 5. lake rim, then levee -----------------------------------
                if (lakeA >= 0) hgt = lakeRim(lakeA, mA, hgt, wx, wz);
                if (lakeB >= 0) hgt = lakeRim(lakeB, mB, hgt, wx, wz);
                if (lowerMax > hgt) {
                    // No levee where the column is lake water at the river's own
                    // level: a river that has already dropped to lake level
                    // should open into the lake, not run through it between banks.
                    boolean openIntoLake =
                        (lakeA >= 0 && hgt < net.lakeLevel[lakeA] && lowerMax <= net.lakeLevel[lakeA] + 0.31)
                     || (lakeB >= 0 && hgt < net.lakeLevel[lakeB] && lowerMax <= net.lakeLevel[lakeB] + 0.31);
                    if (!openIntoLake) hgt = lowerMax;
                }
                // Below a fall into the sea, ground the river's valley (at the sea's
                // level past the lip) carved down to near sea level is sea: the
                // coast comes back to the foot of the fall. Before, where the land
                // ran on past the fall (a cliff terrace lower than the river above
                // the lip), the valley cut it down to a flat 0-2 blocks over the
                // sea, 20-30 blocks out, and the stream crossed it to the water:
                // "this weird appendage like shape where they extend out with
                // part of the landmass into the sea and only then fall" (the user,
                // seed 2 at -2442 1001). There the rivers were no falls into the
                // sea at all: they stepped 33 -> 0 onto land nodes at sea level
                // (the cliff strip Coast raises reaches past the node coast) and
                // ran on at 0 to the sea. So the same holds beside any river at
                // the sea's level within MOUTH_EDGES edges of its mouth (nearMouth):
                // its step falls into the inlet. Only ground carved by
                // COVE_CARVED_0 .. _1 (a natural beach, or a low coast's shallow
                // valley, stays), lowered by COVE_DROP, in full at COVE_LOW_0 above
                // the sea and not at all from COVE_LOW_1, so its edge is a short
                // shore, not a wall. Not further up a river at sea level: a long
                // lowland river's whole valley would drown.
                // Also: no ground raised out of the sea there (a higher reach's bank
                // slope, pulled down to the sea-level water's bank by lowerPull,
                // left dry strips at 0 on the sea floor), and natural ground within
                // COVE_NATURAL of the sea floods too (single dry columns stood in the
                // new inlet). The result never goes below -COVE_FLOOR, so sea that
                // was there keeps its floor. (COVE_LOW 1 .. 3 at first: the low
                // ridge between two valleys, carved to 2.1, came out at 0.3, a
                // straight line of dry ground across the inlet, seed 2 at z 996.)
                // Not on a delta: its land is meant to lie just over the sea (by
                // its blended share, so the edge of a delta is no square: the
                // nearest node's yes or no cut 16-block squares into the water).
                double onDelta = (belowFall || atMouth) && hgt < COVE_LOW_1 ? terrain.deltaLand(wx, wz) : 0;
                if ((belowFall || atMouth) && hgt < COVE_LOW_1 && onDelta < 1) {
                    double keep = smoothstep(0, 1, onDelta);
                    double hgt0 = hgt;
                    if (hgt > hNat && hNat < COVE_NATURAL) hgt = hNat;
                    double coveW = Math.max(smoothstep(COVE_CARVED_0, COVE_CARVED_1, carved), 1.0 - smoothstep(0, COVE_NATURAL, hNat));
                    // A sliver: natural sea COVE_SLIVER blocks off on either side (the
                    // foot of the old cliff face stood as a 1-block line 1.4 over the
                    // sea between the sea and the new inlet, seed 2 at -2452 975).
                    if (coveW < 1.0) {
                        for (int k = 0; k < 4 && coveW < 1.0; k++) {
                            terrain.sample(wx + INSET_DX[k] * COVE_SLIVER, wz + INSET_DZ[k] * COVE_SLIVER, tsCove);
                            if (tsCove[TerrainSource.BASE] + tsCove[TerrainSource.DETAIL] < 0) coveW = 1.0;
                        }
                    }
                    double lowered = hgt - COVE_DROP * (1.0 - smoothstep(COVE_LOW_0, COVE_LOW_1, hgt)) * coveW;
                    hgt = Math.min(hgt, Math.max(lowered, Math.min(hgt, -COVE_FLOOR)));
                    hgt = hgt + (hgt0 - hgt) * keep;
                }
                // ---- 5a. distributary banks --------------------------------------
                // A delta's distributary (water at the sea's level; the talon too)
                // gets a bank flush with the water (DIST_BANK_TOP: dry ground in
                // the water's top layer) where the ground beside it is lower:
                // across the delta's low land and on out over the sea to the
                // channel's end, so the claws of a bird's-foot delta show (the
                // user: "apply a small bank to them so they can be spotted").
                // DIST_BANK_W_0 .. _1 blocks wide, by noise along it. A block over
                // the water and 2 wide at first: "too tall, 1 block is enough,
                // make the bank wider as well with a bit of randomness (2 to 4
                // blocks)". Only on columns that are no channel's water (minScore
                // > 0), and open at the channel's end (none from DIST_BANK_OPEN
                // short of it on), so the channel still pours into the sea. (Rejected: a
                // bank sloping down to the sea floor: it fused the banks of two
                // channels close together into one strip of land.)
                if (minScore > 0 && hgt < DIST_BANK_TOP) {
                    double bankW = -1;
                    for (int k = 0; k < ne; k++) {
                        RiverNetwork.Edge e = edges.get(k);
                        if (!e.distributary || epool[k] != 0 || score[k] > DIST_BANK_W_1) continue;
                        if (bankW < 0) {
                            double nz = Noise.fbm(net.seed ^ 0x42414E4BL, wx / DIST_BANK_WAVE, wz / DIST_BANK_WAVE, 3);
                            double t = Math.max(0, Math.min(1, 0.5 + DIST_BANK_CONTRAST * nz));
                            bankW = DIST_BANK_W_0 + (DIST_BANK_W_1 - DIST_BANK_W_0) * t * t;   // mostly narrow, at times wide
                        }
                        if (score[k] > bankW) continue;
                        // (A circle round the end, ehw + bankW + DIST_BANK_OPEN wide, at
                        // first: on a talon as wide as its river, 38 blocks, it took
                        // the whole bank.)
                        if ((lx - e.endX) * e.endDX + (lz - e.endZ) * e.endDZ > -DIST_BANK_OPEN) continue;
                        hgt = DIST_BANK_TOP;
                        break;
                    }
                }
                // (Round 49 raised a tide delta's block-scale sandbars and its
                // shallow water, as mudflats, here; replaced by the braided funnel,
                // Deltas.braid: "placing the mudflats after isnt working".)

                // ---- 5b. plunge pool below a waterfall into the sea --------------
                // (the user: "make sure where it splashes is deeper and wider than
                // usual"). Below the last step of a fall into the sea (RiverNetwork.
                // plunges) the ground is cut to a bowl below sea level, radius and
                // depth growing with the drop; below sea level it fills as sea and
                // joins the plunge basin Coast cuts further out. Without it the
                // fall landed in the stream's own bed, 2 blocks deep (seed 0 at
                // -2384 -1222).
                // Its rim (the user: the wall must not cut "a square into the
                // terrain", but curve, "going outwards or inwards"): a circle round
                // the fall, bulging and cutting in by POOL_WOBBLE (RiverNetwork.
                // wallNoise). The pool is open to the sky only past the lip: for a
                // single fall (a cove) its circle is centred just past the lip and
                // the part of it behind the lip is the grotto of step 5c, under
                // the unbroken ground round the stream; the open edge past the lip
                // wobbles 0-3 blocks out. A fall down ledges (Coast's stairs: more
                // than one step) gets the pool past the last ledge, which it must
                // not eat. Before: the bowl stopped at the step line, a straight
                // wall 20 blocks long behind the fall; then (2026-11-19) the cove's
                // circle was cut open behind the lip too, round a tongue of rock
                // holding the stream: the tongue stood on its own, cut off from the
                // land beside it, and the cut reached under the river upstream
                // (its own edge projects there onto the edge's start), leaving its
                // water standing 30 blocks tall over the pool (the user: "the tip
                // of the waterfall ... is completely disconnected", water falling
                // "through holes"; seed 0 at -3267 768: 467 still water blocks
                // beside air). Never cut under a river or its banks whose water
                // stands above the sea, whichever edge it belongs to.
                boolean aboveSea = best >= 0 && minScore <= POOL_TONGUE && epool[best] > 0;
                for (int k = 0; k < ne && !aboveSea; k++) {
                    if (score[k] >= FLOOR_REACH) continue;
                    RiverNetwork.Edge e = edges.get(k);
                    if (e.lips == 0 || !net.plunges(e.a)) continue;
                    int last = e.lips - 1;                                       // the step into the sea
                    double drop = last == 0 ? e.la : e.stepLevel(last - 1);
                    boolean cove = e.lips == 1;
                    double r = Math.min(net.cellSize, 2.0 + POOL_R_PER * drop) * (1.0 + POOL_WOBBLE * RiverNetwork.wallNoise(net.seed, wx, wz));
                    double depth = Math.min(POOL_D_MAX, 3.0 + POOL_D_PER * drop);
                    double[] f = lipFrame[k];
                    double along = (lx - f[0]) * f[2] + (lz - f[1]) * f[3];       // blocks past the lip (negative: behind it)
                    double side = (lz - f[1]) * f[2] - (lx - f[0]) * f[3];        // blocks to the side of the lip's line
                    boolean stream = ed[k] <= ehw[k] + POOL_TONGUE;               // the stream and the rock holding it
                    double open = cove ? lipOpen(wx, wz) : 0.0;
                    if (stream ? epool[k] > 0 : along < open) continue;           // never behind the lip
                    double off = along - (cove ? POOL_SHIFT_COVE : POOL_SHIFT_STAIRS) * r, q = (off * off + side * side) / (r * r);
                    if (q < 1) hgt = Math.min(hgt, -depth * Math.sqrt(1.0 - q));
                }
                // Inland falls (inFall): a round pool past the lip, cut INLAND_POOL
                // depth below the lower river's still level P and filled to P (step
                // 6: a column of the pool that is not water already becomes river
                // water at P), so the fall lands in a small lake of river water.
                // Open only past the lip (lipOpen), never under a river or bank
                // whose water stands above P. A ring INLAND_RIM blocks wide round
                // it is kept at least level with P, so the pool holds.
                int inPool = SealPass.NONE;
                double poolFloor = Double.MAX_VALUE;           // re-applied after the lakes of step 6 (a lake at the foot shapes its own floor)
                for (int k = 0; k < ne; k++) {
                    double[] f = inFall[k];
                    if (f == null || score[k] >= FLOOR_REACH) continue;
                    int P = (int) f[4];
                    double drop = f[5];
                    // Only beside the stretch at P: never under the upper stream or
                    // its banks, nor over a lower stretch past the next step (in a
                    // cascade the pool's water stood beside the lower water and
                    // poured into it; seed 2026 at 1987 404, 18 -> 12 -> 6 -> 0).
                    // On the fall's own edge, the upper side is excluded by `along`
                    // below (its levelAt gives the upper level to banks beside the
                    // lip too: square step zones, which left single columns standing
                    // in the shelf); only a lower stretch past a next step counts.
                    if (best >= 0 && minScore <= POOL_TONGUE && (best == k ? epool[best] < P : epool[best] != P)) continue;
                    if (ed[k] <= ehw[k] + POOL_TONGUE && epool[k] < P) continue;
                    double r = Math.min(net.cellSize, 2.0 + INLAND_POOL_R_PER * drop) * (1.0 + POOL_WOBBLE * RiverNetwork.wallNoise(net.seed, wx, wz));
                    double along = (lx - f[0]) * f[2] + (lz - f[1]) * f[3], side = (lz - f[1]) * f[2] - (lx - f[0]) * f[3];
                    if (along < lipOpen(wx, wz)) continue;                                      // never behind the lip
                    double off = along - POOL_SHIFT_COVE * r, q = (off * off + side * side) / (r * r);
                    if (q < 1) {
                        double depth = Math.min(INLAND_POOL_D_MAX, 2.0 + INLAND_POOL_D_PER * drop);
                        poolFloor = Math.min(poolFloor, P - depth * Math.sqrt(1.0 - q));
                        hgt = Math.min(hgt, poolFloor);
                        inPool = Math.max(inPool, P);
                    } else if (minScore > 0 && P > 0) {
                        // (Not at the sea's level: the sea is the water there.)
                        // In front of the fall (past the open edge) a shelf INLAND_SHELF
                        // blocks wide round the pool, flush with the water, to walk on
                        // (the user: "remove some more of the dirt from a wider area
                        // around ... only on front of the waterfall"); then the rim, at
                        // least level with the water, so the pool holds.
                        // Measured from the pool's radius without its wobble, which
                        // changes within a few blocks and left single columns standing
                        // in the shelf (seed 0 at -2014 -1156).
                        double r0 = Math.min(net.cellSize, 2.0 + INLAND_POOL_R_PER * drop);
                        double out = Math.sqrt(q) * r - r0;
                        // The shelf stands a block over the water (a bank: flush with
                        // the water, dry, it read as an empty notch that should be
                        // full, the user at 297 -827).
                        if (out < INLAND_SHELF) hgt = P + 1.3;
                        else if (out < INLAND_SHELF + INLAND_RIM && hgt < P + 0.3) hgt = P + 0.3;
                    }
                }
                // ---- 5c'. the wall below a fall eases into the land ---------------
                // (the user, 2026-12-10: the walls the lower water's valley cuts past
                // a fall stood "just placed anywhere", a straight cliff along the
                // lip's line across the land; "I just want there to be a smooth
                // transition from waterfall wall to the surrounding terrain"; a
                // curved wall of a fixed shape, tried first, put the same U round
                // every fall). Beside the stream past the lip (the fall itself
                // stays a sheer drop), ground the valley cut lower goes back
                // towards the land behind the lip, mirrored across it (the finished
                // ground of the column as far behind the lip, filled in by
                // WorldModel.roundHeads: only there is it known), fully at the lip
                // and less and less over the next HEAD_FADE_PER x drop blocks
                // (HEAD_FADE_MIN .. HEAD_FADE_MAX, wobbled), so the land runs on
                // past the lip at its own height and shape and eases down into the
                // valley. Never over the natural land or the top of the fall.
                if (minScore > 0.5) {
                    for (int k = 0; k < ne; k++) {
                        if (score[k] >= FLOOR_REACH) continue;
                        double[] f;
                        double low, drop, hw;
                        if (lipFrame[k] != null) {
                            RiverNetwork.Edge e = edges.get(k);
                            if (e.lips == 0) continue;
                            f = lipFrame[k]; low = 0; drop = e.lips == 1 ? e.la : e.stepLevel(e.lips - 2); hw = f[4];
                        } else if (inFall[k] != null) {
                            f = inFall[k]; low = f[4]; drop = f[5]; hw = f[6];
                        } else continue;
                        if (drop < FALL_MIN_HEAD) continue;
                        double along = (lx - f[0]) * f[2] + (lz - f[1]) * f[3];
                        double lat = (lz - f[1]) * f[2] - (lx - f[0]) * f[3];
                        double side = Math.abs(lat) - hw - 1.0;
                        if (along < 0 || side <= 0) continue;
                        double wob = 1.0 + POOL_WOBBLE * RiverNetwork.wallNoise(net.seed, wx, wz);
                        double fadeLen = Math.max(HEAD_FADE_MIN, Math.min(HEAD_FADE_MAX, HEAD_FADE_PER * drop)) * wob;
                        // Rounded corners (the user: where the valley's side walls meet
                        // the wall at the fall "one can still pretty clearly see a sharp
                        // angle ... the shape SHOULD be rounder like an U, although not
                        // always ... u will have to occupy some of the corner water
                        // blocks with terrain"): radius HEAD_ROUND_PER x drop
                        // (HEAD_ROUND_MIN .. HEAD_ROUND_MAX, wobbled); WorldModel.
                        // roundHeads finds the side wall, if there is one that near.
                        double round = Math.max(HEAD_ROUND_MIN, Math.min(HEAD_ROUND_MAX, HEAD_ROUND_PER * drop)) * wob;
                        if (along >= Math.max(fadeLen, round)) continue;
                        float hwt = (float) (1.0 - smoothstep(0, fadeLen, along));
                        if (headReq[c] == null || hwt > headReq[c][2])
                            headReq[c] = new float[] {(float) (wx - 2 * (along + 0.5) * f[2]), (float) (wz - 2 * (along + 0.5) * f[3]), hwt,
                                (float) (p.seaTopY + Math.min(hNat, low + drop + LAKE_BANK)),
                                (float) (lat < 0 ? f[3] : -f[3]), (float) (lat < 0 ? -f[2] : f[2]), (float) along, (float) round, (float) f[2], (float) f[3]};
                    }
                }

                // ---- 6. wetness ------------------------------------------------
                int lv = SealPass.NONE, fl = 0;       // lv: water surface level; pv: still-water level; fd: flow level on top
                for (int k = 0; k < 2; k++) {
                    int lk = k == 0 ? lakeA : lakeB;
                    if (lk < 0 || hgt >= net.lakeLevel[lk] || (lv != SealPass.NONE && net.lakeLevel[lk] <= lv)) continue;
                    double f = lakeFloor(lk, k == 0 ? mA : mB, hgt, wx, wz, true);
                    if (f < net.lakeLevel[lk]) {
                        lv = net.lakeLevel[lk];
                        fl |= ColumnPatch.LAKE;
                    }
                    hgt = f;                           // at or above the level: dry ground of an island
                }
                int pv = lv, fd = 0;
                RiverNetwork.Edge eBest = best >= 0 && minScore <= 0 ? edges.get(best) : null;
                if (eBest != null) {
                    int T = etop[best], P = epool[best];
                    // No falling water where nothing feeds it (curtainBlocked).
                    if (T - P >= 2 && eflow[best] >= 1 && curtainBlocked(eBest, lx, lz, T)) T = P;
                    // Channel: parabolic cross-section below the STILL level,
                    // 1 block deep at the edge. Flowing water on top changes nothing here.
                    // Plus a few slight bumps and dips (riverBedBump); never above
                    // P - 0.5, so the water stays at least 1 block deep.
                    // The bed is shaped as in real rivers by the bends and by how
                    // fast the water runs (Edge.speed; the user, 2026-12-10: "make
                    // speed shape rivers as it does in real life"), bedShape:
                    // in a bend the water spirals and scours the outer bank into
                    // a deep pool while a gently sloping bar builds on the inner
                    // one; fast straight reaches (rapids, riffles) are wide, flat
                    // and shallow, slow ones deeper and rounder. The edge stays 1
                    // block deep, so the banks do not change.
                    double q = bestD / bestW;
                    double[] shape = bedShape(eBest.speed(), ebend[best], q, bestW);
                    double u = shape[0];
                    double dd = (bestDepth - 0.5) * shape[1];
                    double bed = P - 0.5 - dd * (1.0 - Math.pow(Math.min(1.0, u), shape[2])) + riverBedBump(wx, wz, bestDepth, Math.min(1.0, u));
                    if (bed > P - 0.5) bed = P - 0.5;
                    if (bed < hgt) hgt = bed;
                    if (lv == SealPass.NONE || T > lv) {
                        pv = lv == SealPass.NONE ? P : Math.max(P, lv);
                        lv = T;
                        fd = pv < lv ? eflow[best] : 0;
                    }

                    fl |= ColumnPatch.RIVER;
                }
                if (poolFloor < hgt) hgt = poolFloor;
                if (inPool != SealPass.NONE && lv == SealPass.NONE && hgt < inPool) {
                    lv = pv = inPool;                                  // an inland fall's pool
                    fl |= ColumnPatch.RIVER;
                }
                if (lv == SealPass.NONE && hgt >= 0 && mA + mB == 0 && minScore > DLAKE_CLEARANCE) {
                    // Depression lake: water only where the natural ground is below the
                    // level of a closed hollow it lies in (see findLakes). The ground
                    // is left exactly as it is: the shoreline is its own contour line.
                    int dl = depressionLevel(wx, wz, hgt);
                    if (dl != SealPass.NONE) {
                        lv = pv = dl;
                        fl |= ColumnPatch.LAKE | ColumnPatch.POND;
                    }
                }
                // A lake stays a lake where its floor dips under the sea's level (p.lakesOverSea: enclosed seas are lakes).
                if (hgt < 0 && !(p.lakesOverSea && (fl & ColumnPatch.LAKE) != 0)) {
                    if (lv < 0) lv = 0;
                    if (pv < 0) pv = 0;
                    if (pv > lv) pv = lv;
                    if (pv == lv) fd = 0;
                    fl |= ColumnPatch.OCEAN;
                }
                if (carved >= 1.0) fl |= ColumnPatch.CARVED;     // a river's or lake's valley lowered it (soil goes down the walls, see the mod)

                int g = (int) Math.floor(hgt);

                // ---- 5c. (waterfall grottoes) -------------------------------------
                // The hollow behind a fall is no longer cut here: core.terrain.
                // FallBlast blasts it out from where the water lands (the user,
                // 2026-12-10: the grottoes "usually look ugly"). Before, a dome
                // GROTTO_DEPTH_PER x drop deep was hollowed round the cove's rim
                // and under the tongue behind the curtain.
                int grLo = Integer.MAX_VALUE, grHi = Integer.MIN_VALUE;
                // Wave-cut notches at the foot of stone cliffs and sea stacks
                // (TerrainSource.notch): hollow from 1-2 blocks under sea level
                // (notchFloor; the mod fills that part with sea water) up to the
                // notch's height, under the same roof.
                if (g >= GROTTO_ROOF + 2 && (fl & (ColumnPatch.RIVER | ColumnPatch.LAKE)) == 0) {
                    double nh = terrain.notch(wx, wz);
                    int hi = (int) Math.floor(Math.min(nh, g - GROTTO_ROOF));
                    if (hi >= 2) {
                        grLo = Math.min(grLo, terrain.notchFloor(wx, wz));
                        grHi = Math.max(grHi, hi);
                    }
                }
                grottoLo[c] = grLo;
                grottoHi[c] = grHi;
                ground[c] = g;
                top[c] = lv;
                pool[c] = pv;
                flowLv[c] = fd;
                flags[c] = fl;

                // ---- 7. overhang allowance for the mod -------------------------
                double ov = smoothstep(8, 40, minScore) * (mA + mB > 0 ? 0 : 1) * smoothstep(3, 12, hgt)
                          * ts[TerrainSource.RUGGEDNESS];
                overhang[c] = (byte) (int) (ov * 255.0);

                // ---- 8. distance to river or lake water (see ColumnPatch) ------
                double wd = (fl & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0 ? 0 : Math.max(0, minScore);
                wd = Math.min(wd, net.lakeWaterDistance(lx, lz));                      // lakes on rivers
                if (wd > 0 && minScore > DLAKE_CLEARANCE - SHIELD_REACH)               // lakes in hollows (never near rivers)
                    for (DLake l : ponds) wd = Math.min(wd, shieldDistance(l.distance(bx, bz)));
                waterDist[c] = (byte) (int) Math.min(127, wd);

                // ---- 9. stony banks (stonyBank) --------------------------------
                if (best >= 0 && (fl & (ColumnPatch.OCEAN | ColumnPatch.LAKE)) == 0)
                    stony[c] = stonyBank(edges.get(best), minScore, ebend[best], et[best], ehw[best], wx, wz);
            }
        }

        fillGrottoPillars(W, H, ground, grottoLo, grottoHi);
        keepGrottoesDry(W, H, ground, pool, grottoLo, grottoHi);
        openFromOutside(W, H, ground, grottoLo, grottoHi);
        coverStepFeet(W, H, ground, pool, top, flowLv);
        SealPass.apply(W, H, ground, pool, top, flags, sealBottom);

        // ---- pack the inner rectangle, converting levels to absolute y --------
        ColumnPatch out = new ColumnPatch(x0, z0, w, h);
        for (int z = 0; z < h; z++) {
            for (int x = 0; x < w; x++) {
                int c = (z + MARGIN) * W + (x + MARGIN), o = z * w + x;
                int gy = clampY(p.seaTopY + ground[c]);
                if (top[c] == SealPass.NONE) {
                    out.waterY[o] = ColumnPatch.NO_WATER;
                    out.poolY[o] = ColumnPatch.NO_WATER;
                } else {
                    // Clamping to the build limits must not break I1. (Terrain is
                    // capped well below the limit upstream; this is a guard.)
                    int wy = Math.max(p.minGroundY + 1, clampY(p.seaTopY + top[c]));
                    int py = Math.min(wy, Math.max(p.minGroundY, clampY(p.seaTopY + pool[c])));
                    if (gy > wy - 1) gy = wy - 1;
                    if (gy > py - 1) gy = py - 1;               // still water always stands on the bed
                    if (py < wy) out.flow[o] = (byte) Math.max(1, Math.min(7, flowLv[c]));
                    out.waterY[o] = (short) wy;
                    out.poolY[o] = (short) py;
                }
                out.groundY[o] = (short) gy;
                out.sealBottomY[o] = (short) Math.max(p.minGroundY, Math.min(gy + 1, p.seaTopY + sealBottom[c]));
                if (grottoLo[c] <= grottoHi[c]) {
                    int glo = p.seaTopY + grottoLo[c], ghi = Math.min(gy - GROTTO_ROOF, p.seaTopY + grottoHi[c]);
                    if (glo < ghi) {
                        out.grottoLoY[o] = (short) glo;
                        out.grottoHiY[o] = (short) ghi;
                        // The seal (ground that must stay solid) is only the roof above it.
                        if (out.sealBottomY[o] <= ghi) out.sealBottomY[o] = (short) Math.min(gy + 1, ghi + 1);
                    }
                }
                out.flags[o] = (byte) flags[c];
                out.overhang[o] = (flags[c] & ColumnPatch.SEALED) != 0 ? 0 : overhang[c];
                out.waterDist[o] = waterDist[c];
                out.stony[o] = stony[c];
                if (headReq[c] != null) {
                    if (out.heads == null) out.heads = new float[w * h][];
                    out.heads[o] = headReq[c];
                }
                if (raised != null) raised[o] = top[c] == SealPass.NONE && natural[c] != Integer.MAX_VALUE ? Math.max(0, ground[c] - natural[c]) : 0;
            }
        }
        return out;
    }

    // ------------------------------------------------------------------------
    // River edges
    // ------------------------------------------------------------------------

    /*
     * River edges wobble (the user, 2026-11-19: "give river bank edges some
     * randomness like the edge of lakes, but about 3x smoother"). Before, a
     * river's edge was a smooth curve at its half width from the centre line.
     * Now each channel's half width moves in and out by up to
     * RIVER_EDGE_WOBBLE blocks (at most RIVER_EDGE_SHARE of the half width,
     * so creeks never pinch shut), by fbm noise of two octaves, the larger
     * RIVER_EDGE_WAVELENGTH across: three times the lake shores'
     * (SHORE_WAVELENGTH, three octaves) at about the same size, so the edge
     * bends about a third as sharply. Both banks follow the one noise field:
     * narrow rivers widen and narrow along their course, wide ones wander on
     * each side. Bed, banks, levees and valley walls are all measured from the
     * water's edge (rasterize, step 2b), so they follow it.
     *
     * Not where water of another level is near (riverEdgeFade: two rivers side
     * by side at different levels, a step, a split's other channel stepping
     * elsewhere) or near a lake on a river (it has its own shore wobble):
     * there the edges stay as they were, so the wobble opens no new seams
     * between waters. The biome test (riverLevelInside) keeps the plain edge:
     * the river biome starts BIOME_INSET blocks in, more than the wobble.
     */
    static final double RIVER_EDGE_WOBBLE = 2.0, RIVER_EDGE_SHARE = 0.3, RIVER_EDGE_WAVELENGTH = 42.0;
    /** No wobble where another water's edge, at another level, is this close (blocks); all of it from 4 blocks further. */
    static final double RIVER_EDGE_CLEAR = 6.0;
    /** ... nor within two half widths plus this many blocks of a step along the river (its quadrants and flowing water); all of it 8 blocks further. */
    static final double RIVER_EDGE_STEP_ROOM = 8.0;

    /**
     * Share of the edge wobble a column gets (0..1), from the nearby channels
     * (score: distance to the water's edge before the wobble; pool: still
     * level; step: distance along the river to its nearest step; hw: half
     * width): none where a channel at another still level than the nearest
     * one (best) is within RIVER_EDGE_CLEAR, or where a channel that close
     * has a step within 2 hw + RIVER_EDGE_STEP_ROOM. Still levels only, never
     * the surface: ramps (flowing water below steps) change the surface and
     * must leave ground and banks as they are.
     */
    private static double riverEdgeFade(double[] score, int[] pool, double[] step, double[] hw, int best, int ne) {
        double other = Double.MAX_VALUE, room = Double.MAX_VALUE;
        for (int k = 0; k < ne; k++) {
            if (score[k] == Double.MAX_VALUE) continue;
            if (k != best && pool[k] != pool[best]) other = Math.min(other, score[k]);
            if (score[k] < RIVER_EDGE_CLEAR + 4 && step[k] != Double.MAX_VALUE)
                room = Math.min(room, step[k] - 2 * hw[k] - RIVER_EDGE_STEP_ROOM);
        }
        return smoothstep(RIVER_EDGE_CLEAR, RIVER_EDGE_CLEAR + 4, other) * smoothstep(0, 8, room);
    }

    // ------------------------------------------------------------------------
    // River beds
    // ------------------------------------------------------------------------

    /**
     * How much river beds vary (the user: "random like the lake floor, just
     * not as much ... a few slight bumps", then 4 times that, then back to
     * twice): up to RIVER_BED_BUMP blocks up or down, or RIVER_BED_ROUGH of
     * the depth below the 1-block edge in deep rivers (6 deep: 2.75 blocks).
     * Bumps stop where the water would be less than 1 block deep, so they
     * show as shallows; dips go down freely. Lake floors vary by 0.35-0.85 of
     * their whole depth (lakeFloor). History: 0.25 of the depth alone (3 % of
     * river columns changed by a block, most rivers being 2 deep in the
     * middle); 0.6 blocks or 0.25 of it (9 %); 2.4 or 1.0 (41 %, too much).
     */
    static final double RIVER_BED_BUMP = 1.2, RIVER_BED_ROUGH = 0.5;
    /** Size of the bumps and dips (blocks): two octaves, the larger about this long. */
    static final double RIVER_BED_WAVELENGTH = 14.0;

    /**
     * Blocks by which the bed at world (wx, wz) is raised (positive) or
     * lowered (negative), in a channel depth deep at its middle, at q = share
     * of the half width from the centre line: full across the middle, fading
     * to 0 at the edge, so banks keep their 1-block-deep first water column.
     */
    double riverBedBump(double wx, double wz, double depth, double q) {
        double n = Noise.fbm(net.seed ^ 0x42454453L, wx / RIVER_BED_WAVELENGTH, wz / RIVER_BED_WAVELENGTH, 2);
        n = n < -1 ? -1 : (n > 1 ? 1 : n);
        double q2 = q * q;
        return Math.max(RIVER_BED_BUMP, RIVER_BED_ROUGH * (depth - 0.5)) * n * (1.0 - q2 * q2);
    }

    // ------------------------------------------------------------------------
    // Valley walls
    // ------------------------------------------------------------------------

    /**
     * Ground a river leaves at distance s (blocks) from its water edge, where
     * the valley floor is at level base (the smoothed still level,
     * Edge.carveLevel) and the natural ground at hNat. Never above hNat, never
     * below base. Two shapes, blended by straightness:
     *
     *   1 = STRAIGHT CUT (the only shape before): walls rise bankSlope / size
     *       blocks per block from the water, so the river cuts a straight
     *       slope into any ground higher than that; the cut fades back into
     *       the natural ground over the outer half of the reach.
     *   0 = S-SHAPED, like an eroded valley: a flat floor by the river, the
     *       wall rising slowly, then steeply, then rounding off into the
     *       natural ground at the reach: ground = base + (hNat - base) * S(x),
     *       x = s / reach, S(x) = x^3 / (x^3 + (1 - x)^3) (flat at both ends,
     *       3 times the average steepness in the middle). The natural ground's
     *       own bumps stay, scaled down towards the floor.
     *
     * size (MIN_CARVE_SIZE 0.10 .. 1) is how far into the terrain the valley
     * reaches: reach = valleyRadius * size; at 0.5 the valley is half as wide
     * and its walls twice as steep, at 0.10 the river runs in a gorge 4.8
     * blocks from wall to water, keeping nearly all of the original ground.
     * Both vary over the world with smooth noise (valleyStraightness,
     * valleyCarveSize), so valleys are not all the same 35 degree cut.
     *
     * Lakes carve their shores with the same function (rasterize, step 4):
     * s is the distance from the lake's water (lakes on rivers: from their
     * ShoreField, outward; lakes in hollows: from their DLake distances) and
     * base is the lake's level plus LAKE_BANK.
     */
    double valleyHeight(double hNat, double base, double s, double straight, double size) {
        double d = hNat - base;
        if (d <= 0) return hNat;
        double reach = p.valleyRadius * size;
        double cut = Math.min(hNat, base + s * p.bankSlope / size);
        double lin = cut + smoothstep(0.5 * reach, reach, s) * (hNat - cut);
        double x = Math.min(1.0, s / reach), x3 = x * x * x, y3 = (1 - x) * (1 - x) * (1 - x);
        double sig = base + d * x3 / (x3 + y3);
        return straight * lin + (1 - straight) * sig;
    }

    /**
     * For in-game inspection (/resonic valley): distance in blocks from world
     * (wx, wz) to the water edge of the nearest river channel (negative inside
     * it) and that river's still level there (blocks above the top sea water
     * block), as {distance, level}; null if no channel is within maxDist.
     */
    public double[] nearestChannel(double wx, double wz, double maxDist) {
        double lx = wx - originX, lz = wz - originZ;
        int ci = (int) Math.floor(lx / net.cellSize), cj = (int) Math.floor(lz / net.cellSize);
        int reach = (int) Math.ceil((maxDist + 1.6 * net.maxHalfWidth) / net.cellSize) + 2;
        RiverNetwork.Edge e = new RiverNetwork.Edge();
        double best = Double.MAX_VALUE, level = 0;
        for (int j = Math.max(0, cj - reach); j <= Math.min(net.h - 1, cj + reach); j++) {
            for (int i = Math.max(0, ci - reach); i <= Math.min(net.w - 1, ci + reach); i++) {
                int a = j * net.w + i;
                if (!net.hasEdge(a)) continue;
                net.edge(a, e);
                double d = e.project(lx, lz) - (e.wa + (e.wb - e.wa) * e.projT);
                if (d < best) {
                    best = d;
                    level = e.levelAt(lx, lz);
                }
            }
        }
        for (int q = 0; q < net.sidePieces(); q++) {                                    // side channels of split rivers
            if (!net.sidePieceNear(q, lx, lz, lx, lz, maxDist)) continue;
            net.sideEdge(q, e);
            double d = e.project(lx, lz) - (e.wa + (e.wb - e.wa) * e.projT);
            if (d < best) {
                best = d;
                level = e.levelAt(lx, lz);
            }
        }
        return best <= maxDist ? new double[] {best, level} : null;
    }

    /**
     * For in-game inspection: distance in blocks from world (wx, wz) to the
     * water of the nearest lake (on a river or in a hollow; 0 in it) as the
     * carved shores measure it, and that lake's level, as {distance, level};
     * null if no lake is within maxDist.
     */
    public double[] nearestLake(double wx, double wz, double maxDist) {
        int x = (int) Math.floor(wx), z = (int) Math.floor(wz);
        double best = Double.MAX_VALUE, level = 0;
        ArrayList<Integer> ids = new ArrayList<>();
        ArrayList<ShoreField> fields = shoreFieldsNear(x, z, 1, 1, ids);
        for (int q = 0; q < fields.size(); q++) {
            double s = Math.max(0, fields.get(q).outAt(wx, wz) - 0.5 * fields.get(q).res());
            if (s < best) { best = s; level = net.lakeLevel[ids.get(q)]; }
        }
        for (DLake l : depressionLakesNear(x, z, 1, 1)) {
            int d = l.distance(x, z);
            if (d == Integer.MAX_VALUE) continue;
            double s = Math.max(0, d - 0.5);
            if (s < best) { best = s; level = l.level(); }
        }
        return best <= maxDist ? new double[] {best, level} : null;
    }

    /**
     * Least valley straightness: at least this much of the straight cut is
     * always blended in (the user: never below 0.1). The pure S-shape (0) left
     * a dead flat floor ending in a wall.
     */
    public static final double MIN_STRAIGHTNESS = 0.1;

    /**
     * Valley wall straightness at world (wx, wz), MIN_STRAIGHTNESS (nearly
     * S-shaped) .. 1 (straight cut): noise about 160 node spacings across
     * (2560 blocks at scale 1; it changed 4 times faster at first, too fast for
     * the user), often at either end (12 % of the land at the lowest value).
     */
    public double valleyStraightness(double wx, double wz) {
        double v = 0.5 + 0.8 * Noise.simplex(net.seed ^ 0x5354524CL, wx / (160 * net.cellSize), wz / (160 * net.cellSize));
        return v < MIN_STRAIGHTNESS ? MIN_STRAIGHTNESS : (v > 1 ? 1 : v);
    }

    /** Smallest and largest valley carve size (see valleyHeight). At the minimum a valley reaches 4.8 blocks: a gorge. */
    public static final double MIN_CARVE_SIZE = 0.10, MAX_CARVE_SIZE = 1.0;

    /**
     * Valley carve size at world (wx, wz), MIN_CARVE_SIZE (a narrow gorge with
     * near-vertical walls) .. 1 (as wide as valleyRadius), from noise about
     * 136 node spacings across (2176 blocks at scale 1). Wide valleys are the
     * most common (the user: "square the values so they all come closer to
     * 1"): the noise's distance from the top of the range is squared, so a
     * value half way up becomes three quarters of the way. Before, sizes were
     * spread evenly (median 0.55, 8 % of the land at 0.9 or more, 20 % below
     * 0.3); now the median is 0.78, 32 % is at 0.9 or more, 8 % below 0.3.
     */
    public double valleyCarveSize(double wx, double wz) {
        double v = 1.4 * Noise.simplex(net.seed ^ 0x43525653L, wx / (136 * net.cellSize), wz / (136 * net.cellSize));
        v = v < -1 ? -1 : (v > 1 ? 1 : v);
        double below = 0.5 * (1 - v);                  // 0 at the top of the range, 1 at the bottom
        return MIN_CARVE_SIZE + (MAX_CARVE_SIZE - MIN_CARVE_SIZE) * (1 - below * below);
    }

    // ------------------------------------------------------------------------
    // Lakes on rivers ("node lakes"): ownership, rim and floor
    // ------------------------------------------------------------------------

    /** The lakes owning the 4 nodes around a column, with their weights. Scratch object, see lakesAround. */
    private static final class LakeMix {
        int a = -1, b = -1;
        double ma, mb;
    }

    /**
     * Which lakes own the 4 nodes around grid-local (lx, lz). m = bilinear
     * weight of a lake's nodes: 1 deep inside the lake's node set, 0 on its
     * outer boundary. A third lake around one cell is ignored; SealPass covers it.
     */
    private void lakesAround(double lx, double lz, LakeMix out) {
        out.a = out.b = -1;
        out.ma = out.mb = 0;
        double u = lx / net.cellSize - 0.5, v = lz / net.cellSize - 0.5;
        int i0 = (int) Math.floor(u), j0 = (int) Math.floor(v);
        double fx = u - i0, fz = v - j0;
        for (int q = 0; q < 4; q++) {
            int ni = i0 + (q & 1), nj = j0 + (q >> 1);
            if (ni < 0 || nj < 0 || ni >= net.w || nj >= net.h) continue;
            int id = net.lakeId[nj * net.w + ni];
            if (id < 0) continue;
            double wgt = ((q & 1) == 0 ? 1 - fx : fx) * ((q >> 1) == 0 ? 1 - fz : fz);
            if (id == out.a || out.a < 0) { out.a = id; out.ma += wgt; }
            else if (id == out.b || out.b < 0) { out.b = id; out.mb += wgt; }
        }
    }

    /**
     * Near the outer boundary of a lake's node set (m -> 0) terrain is forced
     * above the lake level, so the lake is closed by construction. The
     * threshold m0 wobbles with noise so shorelines do not follow the node
     * grid; it stays >= 0.05, which keeps the guarantee.
     */
    /**
     * The embankment outside lakes on rivers at grid-local (lx, lz) (world
     * wx, wz): the highest of lake level + LAKE_BANK - LAKE_EMBANK_SLOPE x
     * (blocks past the rim) over the lake nodes within 2 nodes, the rim one
     * node (straight-line) from a lake node, wobbled by up to EMBANK_WOBBLE
     * blocks; -infinity if no lake is near or the rim is more than
     * LAKE_EMBANK_REACH away. Lowered by riverReduce (what the rivers' valleys
     * took off the column), coming in over the first EMBANK_RIVER_FADE blocks
     * past the rim: right at the rim, which the rivers do not carve, the
     * embankment meets it; with the full amount there, a river valley 10
     * blocks off left a step of 4-5 at the rim's edge.
     */
    private double lakeEmbankment(double lx, double lz, double wx, double wz, double riverReduce, double ground,
                                  double[] liftLevel, double[] liftW, double[] liftS, int nl) {
        double u = lx / net.cellSize - 0.5, v = lz / net.cellSize - 0.5, best = Double.NEGATIVE_INFINITY;
        int i0 = (int) Math.floor(u), j0 = (int) Math.floor(v);
        double wob = EMBANK_WOBBLE * Noise.fbm(net.seed ^ 0x454D424BL, wx / 12.0, wz / 12.0, 2);
        // Every node whose slope can reach here (1 + LAKE_EMBANK_REACH / cell,
        // 2.5 nodes at xz scale 1): a narrower window dropped a lake node from
        // one row of columns to the next and cut the slope off along a node line
        // (seed 0 at 250 -840: 36 over 23).
        int reachNodes = (int) Math.ceil(1.0 + (LAKE_EMBANK_REACH + EMBANK_WOBBLE) / net.cellSize) + 1;
        for (int j = j0 - reachNodes; j <= j0 + reachNodes; j++) {
            for (int i = i0 - reachNodes; i <= i0 + reachNodes; i++) {
                if (i < 0 || j < 0 || i >= net.w || j >= net.h) continue;
                int id = net.lakeId[j * net.w + i];
                if (id < 0) continue;
                // Blocks past the rim. The wobble only ever moves the slope's top
                // outwards: at the edge of the lake's nodes (one node from one) it
                // must start at the rim's height; a signed wobble put it up to 4
                // blocks out there, and the rim stood 5-8 above it.
                // The lake's area is a union of squares (a node's bilinear support,
                // one node each way); measured from a rounded square (p = 4 norm),
                // the slope starts at the squares' sides and rounds their corners by
                // about 3 blocks. (A circle of one node lay up to 5 blocks inside
                // the sides, and the rim stood above the slope's top there.)
                double du = Math.abs(u - i), dv = Math.abs(v - j);
                double norm = Math.sqrt(Math.sqrt(du * du * du * du + dv * dv * dv * dv));
                double past = (norm - 1.0) * net.cellSize - Math.abs(wob);
                if (past > LAKE_EMBANK_REACH) continue;
                double req = net.lakeLevel[id] + LAKE_BANK - LAKE_EMBANK_SLOPE * Math.max(0, past)
                    - riverReduce * smoothstep(0, EMBANK_RIVER_FADE, past);
                // Pulled towards lower water the column belongs to (lowerPull), past
                // the rim: below a lake's outlet fall the river's own banks rule.
                req += (lowerPull(req, net.lakeLevel[id] + LAKE_BANK, Math.max(0, past), liftLevel, liftW, liftS, nl) - req) * smoothstep(0, PULL_IN, past);
                // Over the outer part of its reach it blends into the ground there,
                // so where the land lies far below the lake it does not end in a wall
                // at LAKE_EMBANK_REACH (seed 0 at 263 -833: 26 beside 35).
                double fade = 1.0 - smoothstep(0.6 * LAKE_EMBANK_REACH, LAKE_EMBANK_REACH, past);
                best = Math.max(best, ground + Math.max(0, req - ground) * fade);
            }
        }
        return best;
    }

    private double lakeRim(int lake, double m, double hgt, double wx, double wz) {
        // Two octaves (28 and 9 blocks), weights summing to 1, so m0 stays within
        // 0.05 .. 0.27. With the first alone, rims made long smooth shores.
        double n = 0.7 * Noise.simplex(net.seed ^ 0x4C414B45L, wx / 28.0, wz / 28.0)
                 + 0.3 * Noise.simplex(net.seed ^ 0x4C414B46L, wx / 9.0, wz / 9.0);
        double m0 = 0.05 + 0.11 * (1.0 + n), x = Math.max(0, m - m0);
        // Crater lakes keep the crater's own floor (Volcanoes.fillOf: its sediment): the rim
        // holds the shore and falls away fast inside. The plain rule held every lake's floor
        // within about 7 blocks of its water, so a crater 1500 blocks across was a lake 6 deep
        // (the user, 2026-12-12, seed 4 at 3943 2188).
        double drop = net.isCraterLake(lake) ? CRATER_RIM_DROP * x * x : 0;
        return Math.max(hgt, net.lakeLevel[lake] + 0.5 - p.rimStrength * x - drop);
    }

    /** How fast a crater lake's rim requirement falls away inside it (blocks per lake weight squared). */
    static final double CRATER_RIM_DROP = 200.0;
    /** A crater lake's floor is sediment: its shoals and holes reach at most this many blocks (lakeFloor). */
    static final double CRATER_ROUGH = 3.0;

    /**
     * Lake shorelines wobble (the user: lake edges "less smooth"): ground
     * within SHORE_BAND blocks of a lake's level is moved up or down by up to
     * SHORE_WOBBLE blocks (fbm, 3 octaves, the largest SHORE_WAVELENGTH
     * across), fading to nothing at SHORE_BAND, so only the waterline moves:
     * on gentle shores by several blocks (bays, points, the odd islet near the
     * shore), on steep ones hardly. Before, a lake's shore was a contour line
     * of smooth ground (detail is faded out inside lakes on rivers; hollows
     * are smooth), so lakes were rounded blobs.
     */
    static final double SHORE_WOBBLE = 2.2, SHORE_BAND = 4.0, SHORE_WAVELENGTH = 14.0;

    /** Height change by the shoreline wobble for ground at a lake of the given level (see SHORE_WOBBLE). */
    double shoreWobble(double ground, double level, double wx, double wz) {
        double d = Math.abs(ground - level);
        if (d >= SHORE_BAND) return 0;
        double n = Noise.fbm(net.seed ^ 0x53484F52L, wx / SHORE_WAVELENGTH, wz / SHORE_WAVELENGTH, 3);
        return SHORE_WOBBLE * n * (1.0 - smoothstep(0, SHORE_BAND, d));
    }

    /** The wobble for ground among the nodes of lakes on rivers (a and b with weights ma, mb, see lakesAround). */
    private double lakeWobble(int a, double ma, int b, double mb, double ground, double wx, double wz) {
        if (a < 0) return 0;
        int lake = b >= 0 && mb > ma ? b : a;
        return smoothstep(0, 0.1, ma + mb) * shoreWobble(ground, net.lakeLevel[lake], wx, wz);
    }

    /**
     * Ground of block column (x, z) in a lake-in-a-hollow's box, with the
     * shoreline wobble for that lake's level, fading out over the box's outer
     * 4 blocks (findLakes floods with this, rasterize shapes with it).
     */
    private double pondGround(double natural, int level, int bx0, int bz0, int bw, int bh, int x, int z) {
        int edge = Math.min(Math.min(x - bx0, bx0 + bw - 1 - x), Math.min(z - bz0, bz0 + bh - 1 - z));
        if (edge < 0) return natural;
        return natural + smoothstep(0, 4, edge) * shoreWobble(natural, level, x + 0.5, z + 0.5);
    }

    /** Depth of a lake varies by up to this share of itself (per lake, between the two), see lakeFloor. */
    static final double FLOOR_ROUGH_MIN = 0.35, FLOOR_ROUGH_MAX = 0.85;
    /** Size of the largest shoals and holes on a lake floor, in node spacings. */
    static final double FLOOR_ROUGH_WAVELENGTH = 2.5;
    /**
     * Shallow shelf along lake shores: blocks of depth per block from the
     * shore (1 deep at the first water column), varied 30 % either way by
     * noise. Before, the first water column was on average 3 blocks deep and
     * half of them 3 or more (LakeDiag "shores"): the interior digging and the
     * uneven floor reached right up to shores lying well inside a lake's nodes.
     */
    static final double SHELF_SLOPE = 0.35;

    /**
     * Floor of a lake at a column whose terrain (hgt) lies below the lake's
     * level. Four parts:
     *   1. the interior is dug deeper, up to lakeExtraDepth below level - 1;
     *   2. the floor is made uneven: shoals and holes up to
     *      FLOOR_ROUGH_WAVELENGTH node spacings across, in proportion to the
     *      depth, so it stays under water (a share below 1 of the depth; very
     *      rarely a shoal in shallow water reaches the surface as a tiny islet);
     *   3. the lake's islands (RiverNetwork.computeIslands, shaped by
     *      islandHeight): land above the water inside each outline, a gentle
     *      underwater flank around it until it meets the floor;
     *   4. if shelf: the shallow shelf, depth at most 1 + SHELF_SLOPE per block
     *      from the shore (shoreDistance), so lakes deepen gradually.
     *      (The biome source leaves it out: it only asks where water is.)
     * The result can be at or above the level: then the column is dry island
     * ground. Shore, rim and level are untouched, so the lake still holds.
     *
     * Rejected: making the floor uneven in the node heights (digLakeBasins).
     * Nodes are 16+ blocks apart, too coarse for shoals, and an island there
     * would change the flow routing and with it the lake itself.
     */
    double lakeFloor(int lake, double m, double hgt, double wx, double wz, boolean shelf) {
        int lv = net.lakeLevel[lake];
        double f0 = Math.min(hgt, lv - 1 - p.lakeExtraDepth * smoothstep(0.25, 0.9, m));
        double depth = lv - f0;
        double rough = FLOOR_ROUGH_MIN + (FLOOR_ROUGH_MAX - FLOOR_ROUGH_MIN) * Hash.unit(Hash.of(net.seed ^ 0x524F5547L, lake));
        double wl = FLOOR_ROUGH_WAVELENGTH * net.cellSize;
        double f = f0 + (net.isCraterLake(lake) ? Math.min(depth, CRATER_ROUGH) : depth) * rough * Noise.fbm(net.seed ^ 0x464C4F4FL, wx / wl, wz / wl, 3);
        double lx = wx - originX, lz = wz - originZ;
        float[] isl = net.island;
        for (int q = net.islandFirst[lake]; q < net.islandFirst[lake + 1]; q++) {
            int o = q * RiverNetwork.ISL_STRIDE;
            double dx = lx - isl[o + RiverNetwork.ISL_X], dz = lz - isl[o + RiverNetwork.ISL_Z], reach = isl[o + RiverNetwork.ISL_REACH];
            if (dx * dx + dz * dz >= reach * reach) continue;
            f = Math.max(f, lv + islandHeight(q, o, dx, dz, wx, wz));
        }
        if (shelf && f < lv) {
            double slope = SHELF_SLOPE * (1.0 + 0.3 * Noise.simplex(net.seed ^ 0x5348454CL, wx / 48.0, wz / 48.0));
            f = Math.max(f, lv - 1 - slope * Math.max(0, shoreDistance(lake, wx, wz) - 1));
        }
        return f;
    }

    /**
     * Ground of island q relative to the lake's water level (blocks; negative =
     * under water) at offset (dx, dz) from its centre, world position (wx, wz).
     *
     * Outline: an ellipse (half axes r * k along the island's axis, r / k
     * across) whose radius wobbles by up to ISL_WARP with two octaves of noise
     * (a fresh pattern per island), so islands are long, lobed or round.
     * s = distance in units of that wobbling radius (1 = the water's edge).
     * Land (s < 1): ISL_H at full height inside ISL_PLATEAU, falling smoothly
     * to 0 at the edge; plus hills and dips (ISL_RELIEF, noise about 0.7
     * radii across) fading out towards the edge, and a little texture.
     * Under water (s > 1): the flank goes down ISL_SLOPE per block, until the
     * lake floor is lower (lakeFloor takes the higher of the two).
     */
    private double islandHeight(int q, int o, double dx, double dz, double wx, double wz) {
        float[] isl = net.island;
        double r = isl[o + RiverNetwork.ISL_R], k = isl[o + RiverNetwork.ISL_K];
        double ax = isl[o + RiverNetwork.ISL_AX], az = isl[o + RiverNetwork.ISL_AZ];
        double along = (dx * ax + dz * az) / k, across = (-dx * az + dz * ax) * k;
        double d = Math.sqrt(along * along + across * across);
        long salt = net.seed ^ 0x49534C45L ^ (q * 0x9E3779B97F4A7C15L);
        double wl = 0.9 * r + 4;
        // Second octave weak (gain 0.35): lobes and bays, not a jagged star.
        double edge = r * (1.0 + isl[o + RiverNetwork.ISL_WARP] * Noise.fbm(salt, wx / wl, wz / wl, 2, 2.0, 0.35));
        double s = d / edge;
        if (s >= 1) return -isl[o + RiverNetwork.ISL_SLOPE] * (d - edge);
        double base = isl[o + RiverNetwork.ISL_H] * (1.0 - smoothstep(isl[o + RiverNetwork.ISL_PLATEAU], 1.0, s));
        double rl = 0.7 * r + 3;
        double relief = isl[o + RiverNetwork.ISL_RELIEF] * Noise.fbm(salt + 1, wx / rl, wz / rl, 2) * (1.0 - smoothstep(0.4, 1.0, s));
        double texture = 0.35 * Noise.simplex(net.seed ^ 0x544F5050L, wx / 5.0, wz / 5.0) * (1.0 - smoothstep(0.6, 1.0, s));
        return base + relief + texture;
    }

    // ------------------------------------------------------------------------
    // Shore distances of lakes on rivers (for the shallow shelf and the
    // carved shores)
    // ------------------------------------------------------------------------

    /**
     * Distances to the shore of one lake on a river, on a grid of res blocks
     * over the lake's box (its nodes plus one spacing around, plus as far out
     * as a valley reaches), in half blocks, at most 255: dist inward (0 on dry
     * ground), out outward (0 in the water). Built once per lake, when first
     * needed.
     */
    private record ShoreField(int x0, int z0, int res, int w, int h, byte[] dist, byte[] out) {
        /** Blocks from (wx, wz) in to the shore (0 on dry ground and outside the box). */
        double at(double wx, double wz) {
            return lerp(dist, wx, wz, 0);
        }

        /**
         * Blocks from (wx, wz) out to the lake's water, measured from the
         * centres of the last wet samples (the shore itself lies about res / 2
         * further out); Double.MAX_VALUE outside the box.
         */
        double outAt(double wx, double wz) {
            return lerp(out, wx, wz, Double.MAX_VALUE);
        }

        boolean overlaps(int bx, int bz, int bw, int bh) {
            return bx < x0 + (w - 1) * res && bx + bw > x0 && bz < z0 + (h - 1) * res && bz + bh > z0;
        }

        private double lerp(byte[] f, double wx, double wz, double outside) {
            double u = (wx - x0) / res, v = (wz - z0) / res;
            int i = (int) Math.floor(u), j = (int) Math.floor(v);
            if (i < 0 || j < 0 || i >= w - 1 || j >= h - 1) return outside;
            double fx = u - i, fz = v - j;
            int c = j * w + i;
            double a = (f[c] & 0xFF) * (1 - fx) + (f[c + 1] & 0xFF) * fx;
            double b = (f[c + w] & 0xFF) * (1 - fx) + (f[c + w + 1] & 0xFF) * fx;
            return 0.5 * (a * (1 - fz) + b * fz);
        }
    }

    private final java.util.concurrent.ConcurrentHashMap<Integer, ShoreField> shoreFields = new java.util.concurrent.ConcurrentHashMap<>();

    private ShoreField shoreField(int lake) {
        ShoreField f = shoreFields.get(lake);
        if (f == null) {
            f = buildShoreField(lake);                 // pure function of the lake: racing threads agree
            shoreFields.putIfAbsent(lake, f);
        }
        return f;
    }

    /** Distance in blocks from (wx, wz) to the shore of the given lake (0 outside its water). */
    private double shoreDistance(int lake, double wx, double wz) {
        return shoreField(lake).at(wx, wz);
    }

    /** Outward extent of a shore field beyond the lake's nodes: one spacing, plus a valley's reach and a sample. */
    private int shoreFieldMargin(int res) {
        return 1 + (int) Math.ceil((p.valleyRadius + res) / net.cellSize);
    }

    private int shoreFieldRes() {
        return Math.max(1, (int) Math.round(net.cellSize / 8.0));
    }

    /**
     * Where the lake's water is, before its floor is shaped (terrain and rim as
     * rasterize sees them, without river carving), sampled every res blocks
     * (node spacing / 8: 2 blocks at scale 1); then two-pass 3-4 chamfer
     * distances, inward from the dry samples and outward from the wet ones.
     * Islands count as water: their own flanks are gentle already. Samples
     * outside the lake's nodes are dry without sampling the terrain, so the
     * outer band for the carved shores costs little.
     */
    private ShoreField buildShoreField(int lake) {
        int res = shoreFieldRes(), m = shoreFieldMargin(res);
        int i0 = net.lakeBox[4 * lake], j0 = net.lakeBox[4 * lake + 1], i1 = net.lakeBox[4 * lake + 2], j1 = net.lakeBox[4 * lake + 3];
        int x0 = (int) Math.floor(originX + (i0 - m) * net.cellSize), z0 = (int) Math.floor(originZ + (j0 - m) * net.cellSize);
        int w = (int) Math.ceil((i1 - i0 + 1 + 2 * m) * net.cellSize / res) + 1, h = (int) Math.ceil((j1 - j0 + 1 + 2 * m) * net.cellSize / res) + 1;
        int big = 3 * 2 * 128;
        int[] d = new int[w * h], o = new int[w * h];
        double[] ts = new double[3];
        LakeMix mix = new LakeMix();
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                double wx = x0 + i * res + 0.5, wz = z0 + j * res + 0.5;
                lakesAround(wx - originX, wz - originZ, mix);
                boolean wet = false;
                if (mix.a == lake || mix.b == lake) {
                    terrain.sample(wx, wz, ts);
                    double hgt = ts[TerrainSource.BASE] + ts[TerrainSource.DETAIL] * (1.0 - Math.min(1.0, 2.0 * (mix.ma + mix.mb)));
                    hgt += lakeWobble(mix.a, mix.ma, mix.b, mix.mb, hgt, wx, wz);
                    hgt = lakeRim(mix.a, mix.ma, hgt, wx, wz);
                    if (mix.b >= 0) hgt = lakeRim(mix.b, mix.mb, hgt, wx, wz);
                    wet = hgt < net.lakeLevel[lake];
                }
                d[j * w + i] = wet ? big : 0;
                o[j * w + i] = wet ? 0 : big;
            }
        }
        return new ShoreField(x0, z0, res, w, h, chamfer(d, w, h, res), chamfer(o, w, h, res));
    }

    /**
     * Two-pass chamfer distance (3 per straight step, 4 per diagonal step of
     * res blocks) to the nearest 0 entry of d (d is overwritten); returned in
     * half blocks, at most 255.
     */
    private static byte[] chamfer(int[] d, int w, int h, int res) {
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int c = j * w + i, v = d[c];
                if (v == 0) continue;
                if (i > 0) v = Math.min(v, d[c - 1] + 3);
                if (j > 0) {
                    v = Math.min(v, d[c - w] + 3);
                    if (i > 0) v = Math.min(v, d[c - w - 1] + 4);
                    if (i < w - 1) v = Math.min(v, d[c - w + 1] + 4);
                }
                d[c] = v;
            }
        }
        byte[] dist = new byte[w * h];
        for (int j = h - 1; j >= 0; j--) {
            for (int i = w - 1; i >= 0; i--) {
                int c = j * w + i, v = d[c];
                if (v != 0) {
                    if (i < w - 1) v = Math.min(v, d[c + 1] + 3);
                    if (j < h - 1) {
                        v = Math.min(v, d[c + w] + 3);
                        if (i < w - 1) v = Math.min(v, d[c + w + 1] + 4);
                        if (i > 0) v = Math.min(v, d[c + w - 1] + 4);
                    }
                    d[c] = v;
                }
                dist[c] = (byte) Math.min(255, (int) Math.round(2.0 * v * res / 3.0));   // half blocks
            }
        }
        return dist;
    }

    /**
     * The lakes on rivers whose carved shores can reach the block rectangle
     * [x0, x0 + w) x [z0, z0 + h), with their shore fields (built here if
     * needed). A lake's box test comes first, so fields far away are not built.
     */
    private ArrayList<ShoreField> shoreFieldsNear(int x0, int z0, int w, int h, ArrayList<Integer> lakes) {
        ArrayList<ShoreField> out = new ArrayList<>();
        int nLakes = net.lakeLevel.length;
        if (nLakes == 0) return out;
        int m = shoreFieldMargin(shoreFieldRes());
        for (int lake = 0; lake < nLakes; lake++) {
            double ax = originX + (net.lakeBox[4 * lake] - m) * net.cellSize, bx = originX + (net.lakeBox[4 * lake + 2] + 1 + m) * net.cellSize;
            double az = originZ + (net.lakeBox[4 * lake + 1] - m) * net.cellSize, bz = originZ + (net.lakeBox[4 * lake + 3] + 1 + m) * net.cellSize;
            if (bx <= x0 || ax >= x0 + w || bz <= z0 || az >= z0 + h) continue;
            ShoreField f = shoreField(lake);
            if (!f.overlaps(x0, z0, w, h)) continue;
            out.add(f);
            lakes.add(lake);
        }
        return out;
    }

    // ------------------------------------------------------------------------
    // Water for the biome source
    // ------------------------------------------------------------------------

    /** How far inside river or lake water (blocks) a column must lie to get the river biome. */
    public static final double BIOME_INSET = 3.0;
    private static final int[] INSET_DX = {1, -1, 0, 0}, INSET_DZ = {0, 0, 1, -1};

    /**
     * For the biome: the level (blocks above sea level) of the water surface
     * if the column at world (wx, wz) lies at least BIOME_INSET blocks inside a
     * river channel (only if rivers) or a lake (lakes in hollows only if
     * hollows), else SealPass.NONE.
     *
     * Why inside: biomes are decided on a 4-block grid, and Minecraft blends
     * them about 2 blocks either way, so a biome cell that merely touches the
     * water spreads its biome, and that biome's grass and dirt, over the bank.
     * With the river biome kept BIOME_INSET inside, banks and the edge of the
     * water get the land biome instead (a desert river has sand banks).
     *
     * Approximates rasterize() without the river carving (valley walls,
     * channel beds, levees), which only moves a lake's shore by a block or two
     * where a river enters it. Cheap enough for every biome lookup: no chunk is
     * rasterized.
     */
    public int innerWaterLevel(double wx, double wz, boolean rivers, boolean hollows) {
        return waterLevelInside(wx, wz, rivers, hollows, BIOME_INSET);
    }

    /**
     * As innerWaterLevel, at least inset blocks (0 or more) inside the water.
     * Also used to keep structures out of rivers (dev.resonic.world.
     * StructureMover, inset 1).
     */
    public int waterLevelInside(double wx, double wz, boolean rivers, boolean hollows, double inset) {
        if (rivers) {
            int lv = riverLevelInside(wx - originX, wz - originZ, inset);
            if (lv != SealPass.NONE) return lv;
        }
        double[] ts = new double[3];
        LakeMix mix = new LakeMix();
        int lv = lakeLevelAt(wx, wz, ts, mix);
        if (lv != SealPass.NONE) {
            if (inset > 0) for (int k = 0; k < 4; k++) {
                if (lakeLevelAt(wx + INSET_DX[k] * inset, wz + INSET_DZ[k] * inset, ts, mix) != lv) return SealPass.NONE;
            }
            return lv;
        }
        if (!hollows) return SealPass.NONE;
        int x = (int) Math.floor(wx), z = (int) Math.floor(wz), d = (int) inset;
        int dl = depressionLakeLevel(x, z);
        if (dl == SealPass.NONE) return SealPass.NONE;
        for (int k = 0; k < 4; k++) {
            if (depressionLakeLevel(x + INSET_DX[k] * d, z + INSET_DZ[k] * d) != dl) return SealPass.NONE;
        }
        return dl;
    }

    /** Surface level of the river channel holding grid-local (lx, lz) at least inset blocks from its edge, or NONE. */
    private int riverLevelInside(double lx, double lz, double inset) {
        int ci = (int) Math.floor(lx / net.cellSize), cj = (int) Math.floor(lz / net.cellSize);
        int reach = 2 + (int) Math.ceil(1.6 * net.maxHalfWidth / net.cellSize);   // widest channel: river mouths, 1.6 half widths
        RiverNetwork.Edge e = null;
        double best = -inset;
        int level = SealPass.NONE;
        for (int j = Math.max(0, cj - reach); j <= Math.min(net.h - 1, cj + reach); j++) {
            for (int i = Math.max(0, ci - reach); i <= Math.min(net.w - 1, ci + reach); i++) {
                int a = j * net.w + i;
                if (!net.hasEdge(a)) continue;
                if (e == null) e = new RiverNetwork.Edge();
                net.edge(a, e);
                if (lx < e.minX || lx > e.maxX || lz < e.minZ || lz > e.maxZ) continue;
                double d = e.project(lx, lz);
                double s = d - (e.wa + (e.wb - e.wa) * e.projT);                         // as rasterize, step 1
                if (s <= best) {
                    best = s;
                    e.levelAt(lx, lz);
                    level = e.lastTop;
                }
            }
        }
        if (net.nearSideChannel(lx, lz)) {                                               // side channels of split rivers
            for (int q = 0; q < net.sidePieces(); q++) {
                if (!net.sidePieceNear(q, lx, lz, lx, lz, 0)) continue;
                if (e == null) e = new RiverNetwork.Edge();
                net.sideEdge(q, e);
                double s = e.project(lx, lz) - (e.wa + (e.wb - e.wa) * e.projT);
                if (s <= best) {
                    best = s;
                    e.levelAt(lx, lz);
                    level = e.lastTop;
                }
            }
        }
        return level;
    }

    /** Level of lake-on-river water at world (wx, wz) as rasterize() makes it, without river carving; or NONE. */
    private int lakeLevelAt(double wx, double wz, double[] ts, LakeMix mix) {
        lakesAround(wx - originX, wz - originZ, mix);
        if (mix.a < 0) return SealPass.NONE;
        terrain.sample(wx, wz, ts);
        double hgt = ts[TerrainSource.BASE] + ts[TerrainSource.DETAIL] * (1.0 - Math.min(1.0, 2.0 * (mix.ma + mix.mb)));
        hgt += lakeWobble(mix.a, mix.ma, mix.b, mix.mb, hgt, wx, wz);
        hgt = lakeRim(mix.a, mix.ma, hgt, wx, wz);
        if (mix.b >= 0) hgt = lakeRim(mix.b, mix.mb, hgt, wx, wz);
        int lv = SealPass.NONE;
        for (int k = 0; k < 2; k++) {
            int lk = k == 0 ? mix.a : mix.b;
            if (lk < 0 || hgt >= net.lakeLevel[lk] || (lv != SealPass.NONE && net.lakeLevel[lk] <= lv)) continue;
            double f = lakeFloor(lk, k == 0 ? mix.ma : mix.mb, hgt, wx, wz, false);
            if (f < net.lakeLevel[lk]) lv = net.lakeLevel[lk];
            hgt = f;
        }
        return lv;
    }

    // ------------------------------------------------------------------------
    // Depression lakes. Water collects where the natural ground has a closed
    // hollow with no way out, from puddle-sized ponds to lakes a couple of
    // hundred blocks across, away from rivers (a river means the water has a
    // way out). How full a hollow gets depends on how much ground drains into
    // it: the more water flows in, the larger and deeper the lake, up to the
    // hollow's lowest rim point. Every column whose ground is below the water
    // level is water, so the shoreline is the ground's own contour; nothing is
    // dug or built up.
    // ------------------------------------------------------------------------

    /** Hollows are searched per square cell of this many blocks; a lake belongs to the cell holding its lowest point. */
    static final int DLAKE_CELL = 128;
    /** ... in a window this much larger on every side; a lake must fit in it. */
    static final int DLAKE_MARGIN = 64;
    /** The ground is sampled on a grid of this many blocks to find hollows. */
    static final int DLAKE_RES = 4;
    /** Columns are tested for lake water only this far from any river channel (the river valleys are carved; lakes keep further away). */
    static final double DLAKE_CLEARANCE = 48;
    /** The water stays at least this far below the lowest rim point (blocks), so the rim is dry ground. */
    static final double DLAKE_FREEBOARD = 0.3;
    /**
     * Water balance of a lake in a hollow: at average wetness its area settles
     * at about this share of the ground draining into it (the rest of the
     * water is lost again over the lake's surface), capped by the hollow's
     * rim; times wetness squared elsewhere (more water arrives and less of it
     * is lost: findLakes). Scaled by lake_frequency.
     */
    static final double DLAKE_AREA_SHARE = 0.10;
    /**
     * A hollow holds a lake only if at least this much water arrives: the
     * ground draining into it (grid cells of DLAKE_RES blocks: 100 = 1600
     * blocks2 at average wetness) times the wetness there. 600 until the user
     * asked for lakes twice as common outside deserts (2026-11-19); fewer
     * hollows qualify than the threshold suggests, because the creeks (twice
     * as many since) keep lakes DLAKE_CLEARANCE away.
     */
    static final double DLAKE_MIN_INFLOW = 100;
    /** Caves keep clear of ground this close to water (blocks); see ColumnPatch.waterDist and the mod's Shield. */
    static final int SHIELD_REACH = 20;

    /**
     * Carved lake shores (lakes on rivers and in hollows) end this far above
     * the water level, as a river's bank does: the first dry column is flush
     * with the water (its ground block at the water's top block).
     */
    static final double LAKE_BANK = 0.3;
    /** Outward slope (blocks of height per block) of the embankment round a lake above the land beside it. */
    static final double LAKE_EMBANK_SLOPE = 1.0, LAKE_EMBANK_REACH = 18, EMBANK_WOBBLE = 4, EMBANK_RIVER_FADE = 8;

    /**
     * Lifts under valley carving (rasterize, step 4): the water's level +
     * LAKE_BANK (the ground block level with the water) within FLOOR_FLAT
     * blocks of a river or lake, easing off (smoothstep) to nothing at
     * FLOOR_REACH, so a lower valley floor nearby begins only some way off,
     * and nothing ends abruptly. History: a floor falling 1 in 4 from the
     * water's edge at once left the ground a block below the water just past
     * the bank; falling from FLOOR_FLAT, it had to end somewhere (48 blocks,
     * a lake's box) and left cliffs there.
     */
    static final double FLOOR_FLAT = 4.0, FLOOR_REACH = 28.0;
    /** Behind an inland fall's lip (rasterize, 2c): the upper level holds beyond the channel's half width + FALL_BANK only FALL_WEDGE blocks per block up from the lip, easing to the pool's level over FALL_EASE. */
    static final double FALL_BANK = 3.0, FALL_WEDGE = 1.0, FALL_EASE = 8.0;
    /**
     * Plunge pool below a fall into the sea (rasterize, step 5b): radius
     * 2 + POOL_R_PER x drop (at most a node), its rim wobbling by POOL_WOBBLE
     * of it; depth 3 + POOL_D_PER x drop (at most POOL_D_MAX); centre
     * POOL_SHIFT_COVE radii past the lip for a single fall (it wraps round the
     * lip, leaving a tongue POOL_TONGUE blocks wider than the stream), or
     * POOL_SHIFT_STAIRS past the last ledge.
     */
    static final double POOL_R_PER = 0.45, POOL_D_PER = 0.35, POOL_D_MAX = 16, POOL_WOBBLE = 0.22;
    static final double POOL_SHIFT_COVE = 0.35, POOL_SHIFT_STAIRS = 0.9, POOL_TONGUE = 2.0;
    /**
     * Inland falls: a step of at least INLAND_FALL_MIN blocks on a river that
     * does not fall into the sea gets a pool past its lip, radius 2 +
     * INLAND_POOL_R_PER x drop (at most a node), depth 2 + INLAND_POOL_D_PER x
     * drop below the lower level (at most INLAND_POOL_D_MAX), filled with the
     * river's water, a rim INLAND_RIM blocks wide kept level with it; and a
     * grotto behind the curtain as at the sea (step 5c). Seed 0 region 0 0
     * has about 8 such steps.
     */
    static final int INLAND_FALL_MIN = 6;
    static final double INLAND_POOL_R_PER = 0.3, INLAND_POOL_D_PER = 0.25, INLAND_POOL_D_MAX = 6.0, INLAND_RIM = 2.0;
    /** Width of the walkable shelf flush with the water round an inland pool, in front of the fall (blocks). */
    static final double INLAND_SHELF = 2.5;
    /**
     * River bed across the channel (rasterize, step 6), as in real rivers. In a
     * bend the water spirals: it scours the outer bank into a pool and builds a
     * bar on the inner one, so the deepest line moves outwards by up to
     * THALWEG_MAX of the half width as the bend tightens (radius BEND_FULL_R x
     * half width for all of it), mostly from the bend itself, a little more on
     * fast rivers (slow ones BEND_SLOW of it); the outer side is up to
     * OUTER_DEEPER deeper, the inner one rises gently. On fast straight
     * reaches (rapids, riffles) the bottom is flat (up to FAST_FLAT) and
     * up to FAST_SHALLOW shallower: the same water spreads thin when it runs
     * fast; slow straight reaches are deeper and rounder.
     */
    static final double THALWEG_MAX = 0.55, BEND_FULL_R = 3.0, BEND_SLOW = 0.7, OUTER_DEEPER = 0.4, FAST_FLAT = 2.0, FAST_SHALLOW = 0.35;

    /**
     * The bed's shape at a point of a river (see THALWEG_MAX): {u, depth factor,
     * power}, the bed lying (depth - 0.5) x factor x (1 - u^power) below the
     * water's edge level. u is 0 on the deepest line, 1 at the banks.
     * @param spd  the edge's speed (Edge.speed)
     * @param bend projSide * projBend of the edge at the point (positive on the inside of a bend)
     * @param q    distance from the centre line over the half width hw, 0 .. 1
     */
    static double[] bedShape(double spd, double bend, double q, double hw) {
        double sharp = Math.min(1.0, Math.abs(bend) * hw * BEND_FULL_R);
        double shift = THALWEG_MAX * sharp * (BEND_SLOW + (1.0 - BEND_SLOW) * spd);
        double s = bend > 0 ? -q : q;                  // + towards the outer bank
        double u = s >= shift ? (s - shift) / (1.0 - shift) : (shift - s) / (1.0 + shift);
        double pw = 2.0 + FAST_FLAT * spd * (1.0 - sharp);
        // Deeper towards the outer bank (smoothly across: no step in the bed), shallower on fast straight reaches.
        double f = (1.0 + OUTER_DEEPER * sharp * 0.5 * (1.0 + Math.max(-1, Math.min(1, s)))) * (1.0 - FAST_SHALLOW * spd * (1.0 - sharp));
        return new double[] {u, f, pw};
    }

    /** Share of a river's speed at its banks (currentAt). */
    static final double BANK_CURRENT = 0.3;
    /** Share of a river's speed lost in the sharpest bends (currentAt): the spiralling water loses some of its run. */
    static final double BEND_CURRENT_SLOW = 0.25;

    /**
     * How fast the water runs at a point of a river, 0 .. 1 (for the map): the
     * edge's speed (Edge.speed) where the water is deepest, slower where it is
     * shallower (as depth^(2/3), Manning's rule), BANK_CURRENT of it at the
     * banks, across the bed's own shape (bedShape): in a bend the outer side
     * runs faster than the inner one, and sharp bends slow the water by up to
     * BEND_CURRENT_SLOW.
     */
    public static double currentAt(double spd, double bend, double q, double hw) {
        double sharp = Math.min(1.0, Math.abs(bend) * hw * BEND_FULL_R);
        double[] sh = bedShape(spd, bend, q, hw), deep = bedShape(spd, bend, bend > 0 ? -1 : 1, hw);
        double depth = Math.max(0, (1.0 - Math.pow(Math.min(1.0, sh[0]), sh[2])) * sh[1] / Math.max(1e-6, deep[1]));
        return spd * (1.0 - BEND_CURRENT_SLOW * sharp) * (BANK_CURRENT + (1.0 - BANK_CURRENT) * Math.pow(Math.min(1.0, depth), 2.0 / 3.0));
    }
    /** The wall below a fall easing into the land (rasterize, step 5c'): over HEAD_FADE_PER x drop blocks past the lip (HEAD_FADE_MIN .. HEAD_FADE_MAX); falls under FALL_MIN_HEAD keep theirs. */
    static final double HEAD_FADE_PER = 0.4, HEAD_FADE_MIN = 4.0, HEAD_FADE_MAX = 14.0, FALL_MIN_HEAD = 5.0,
        /** Radius of the rounded corners where the valley's side walls meet the wall at a fall (step 5c'). */
        HEAD_ROUND_PER = 1.0, HEAD_ROUND_MIN = 8.0, HEAD_ROUND_MAX = 30.0;
    /** A cove's pool is open from 0 .. 2 x POOL_LIP_WOBBLE blocks past the lip (the edge of the grotto's roof). */
    static final double POOL_LIP_WOBBLE = 1.5;

    /** Blocks past the lip where a cove's pool opens to the sky here (lipOpen: 0 .. 2 x POOL_LIP_WOBBLE). */
    private double lipOpen(double wx, double wz) {
        return POOL_LIP_WOBBLE * (1.0 + RiverNetwork.wallNoise(net.seed ^ 0x4C495050L, wx, wz));
    }
    /**
     * Grotto behind a single fall into the sea (rasterize, step 5c): it
     * reaches GROTTO_DEPTH_PER x drop blocks into the rock behind the curtain
     * (GROTTO_DEPTH_MIN .. GROTTO_DEPTH_MAX), GROTTO_SIDE of that at the sides
     * of the cove; its opening is GROTTO_H_SHARE of the drop high at the rim;
     * both wobble by GROTTO_WOBBLE; its floor is wet in the inner GROTTO_WET
     * of its reach; GROTTO_ROOF blocks of rock always stay above it.
     */
    static final double GROTTO_DEPTH_PER = 0.25, GROTTO_DEPTH_MIN = 2.5, GROTTO_DEPTH_MAX = 7.0, GROTTO_SIDE = 0.6;
    static final double GROTTO_H_SHARE = 0.6, GROTTO_WOBBLE = 0.3, GROTTO_WET = 0.6;
    static final int GROTTO_ROOF = 3;
    /**
     * A column left standing inside a grotto (3 or 4 of its neighbours hollow)
     * is hollowed as far as the lowest of those neighbours' roofs: single
     * rock pillars from the roof to the floor, where the roof's wobble or the
     * ground dipped for one column, looked like props (the user: "big ass
     * pillars coming down"). The roof (GROTTO_ROOF under its ground) stays.
     * One pass over the rasterized rectangle, reading the step 5c values only
     * (order independent); the margin columns see the rectangle's edge as
     * having no grotto beyond it, as the tiles' MARGIN keeps them far from
     * the packed inner part.
     */
    private static void fillGrottoPillars(int W, int H, int[] ground, int[] lo, int[] hi) {
        int[] newLo = lo.clone(), newHi = hi.clone();
        int[] dx = {1, -1, 0, 0}, dz = {0, 0, 1, -1};
        for (int z = 1; z < H - 1; z++) {
            for (int x = 1; x < W - 1; x++) {
                int c = z * W + x;
                int open = 0, roof = Integer.MAX_VALUE, floor = Integer.MIN_VALUE;
                for (int d = 0; d < 4; d++) {
                    int n = c + dz[d] * W + dx[d];
                    if (lo[n] > hi[n]) continue;
                    open++;
                    roof = Math.min(roof, hi[n]);
                    floor = Math.max(floor, lo[n]);
                }
                if (open < 3) continue;
                int h = Math.min(Math.max(hi[c], roof), ground[c] - GROTTO_ROOF);
                int l = lo[c] <= hi[c] ? Math.min(lo[c], floor) : floor;
                if (h >= l + 1) {
                    newLo[c] = l;
                    newHi[c] = h;
                }
            }
        }
        System.arraycopy(newLo, 0, lo, 0, lo.length);
        System.arraycopy(newHi, 0, hi, 0, hi.length);
    }

    /**
     * No grotto air beside still water above the sea: a source block spreads
     * into air on its 4 sides, so a river 4+ blocks deep beside a grotto
     * (whose top is only GROTTO_ROOF under its own ground, a bank level with
     * the water) poured into it (seed 0 at -3267 768: 467 such blocks, the
     * user: water falling "through holes"). Where a grotto overlaps the
     * levels a neighbour's still water fills, it keeps only its part above
     * that water (2+ blocks), else its top goes down to the neighbour's bed;
     * if less than 2 blocks are left, there is no grotto. Falling water (the
     * curtain, still water at the sea under it) does not spread sideways over
     * water, so it may stand beside a grotto. After fillGrottoPillars, so
     * filled pillars obey it too.
     */
    private static void keepGrottoesDry(int W, int H, int[] ground, int[] pool, int[] lo, int[] hi) {
        int[] dx = {1, -1, 0, 0}, dz = {0, 0, 1, -1};
        for (int z = 0; z < H; z++) {
            for (int x = 0; x < W; x++) {
                int c = z * W + x;
                if (lo[c] > hi[c]) continue;
                int h = hi[c], l = lo[c];
                for (int d = 0; d < 4; d++) {
                    int nx = x + dx[d], nz = z + dz[d];
                    if (nx < 0 || nz < 0 || nx >= W || nz >= H) continue;
                    int n = nz * W + nx;
                    if (pool[n] == SealPass.NONE || pool[n] <= 0) continue;
                    // The neighbour's still water fills levels ground + 1 .. pool;
                    // only an overlap with the grotto leaks. (An inland fall's
                    // grotto stands on its pool: floor above the water, no overlap.)
                    if (l > pool[n] || h <= ground[n]) continue;
                    if (h - pool[n] >= 2) l = pool[n] + 1;                    // keep the part above the water
                    else h = ground[n];
                }
                if (h >= l + 1) {
                    hi[c] = h;
                    lo[c] = l;
                }
                else {
                    lo[c] = Integer.MAX_VALUE;
                    hi[c] = Integer.MIN_VALUE;
                }
            }
        }
    }

    /**
     * No still water beside the air over a lower step's water (the user,
     * 2026-12-10; seed 2026 at -2053 92 -1604, a steep creek stepping 94 ->
     * 92 -> 90 -> 88 a block or two apart): there the water below a step,
     * from another step's zone, had its flowing top a block under the still
     * water beside it, so the upper still water stood beside air and poured
     * over. Where a column's water tops out below a neighbour's still level
     * (and its ground lies below that level too), its flowing top is raised to
     * that level: the flowing water a step lays on the water below it. One pass
     * reading only the still levels, so every tile agrees on its margin.
     */
    private static void coverStepFeet(int W, int H, int[] ground, int[] pool, int[] top, int[] flowLv) {
        int[] raise = new int[W * H];
        java.util.Arrays.fill(raise, SealPass.NONE);
        int[] dx = {1, -1, 0, 0}, dz = {0, 0, 1, -1};
        for (int z = 0; z < H; z++) {
            for (int x = 0; x < W; x++) {
                int c = z * W + x;
                if (pool[c] == SealPass.NONE || pool[c] <= 0 || pool[c] <= ground[c]) continue;
                for (int d = 0; d < 4; d++) {
                    int nx = x + dx[d], nz = z + dz[d];
                    if (nx < 0 || nz < 0 || nx >= W || nz >= H) continue;
                    int n = nz * W + nx;
                    if (top[n] == SealPass.NONE || top[n] >= pool[c] || ground[n] >= pool[c]) continue;
                    if (raise[n] == SealPass.NONE || pool[c] > raise[n]) raise[n] = pool[c];
                }
            }
        }
        for (int n = 0; n < W * H; n++) {
            if (raise[n] == SealPass.NONE) continue;
            top[n] = raise[n];
            if (flowLv[n] < 1) flowLv[n] = 1;
        }
    }

    /**
     * Hollows open from the outside in (the user: notches "sometimes forget to
     * remove the outward layer before chipping in the insides, which can even
     * make some blocks float"). A notch's height comes per column from its
     * distance into the cliff, but the roof rule (GROTTO_ROOF under the
     * column's own ground) cuts an outer, lower column shorter than the one
     * behind it, so the inner one was hollowed behind solid rock.
     *
     * A hollow block at level y of column c stays only if one of c's 4
     * neighbours is open at y: above its ground (air or water), or its own
     * hollow there; repeated until nothing changes (open space spreads in
     * level by level, like a flood fill), keeping per column the run of open
     * levels from its lowest. Neighbours outside the rasterized rectangle
     * count as open: a hollow whose way out lies beyond it is kept, as the
     * neighbouring tile, which sees that way out, keeps it too.
     *
     * Then no floating roofs: a hollowed column's roof (hi + 1 .. ground)
     * must touch solid rock on one of its 4 sides at one of those levels,
     * else the column keeps no hollow.
     */
    private static void openFromOutside(int W, int H, int[] ground, int[] lo, int[] hi) {
        int[] dx = {1, -1, 0, 0}, dz = {0, 0, 1, -1};
        for (int pass = 0; pass < 64; pass++) {
            boolean changed = false;
            for (int z = 0; z < H; z++) {
                for (int x = 0; x < W; x++) {
                    int c = z * W + x;
                    if (lo[c] > hi[c]) continue;
                    int start = Integer.MIN_VALUE, end = Integer.MIN_VALUE;
                    for (int y = lo[c]; y <= hi[c]; y++) {
                        boolean open = false;
                        for (int d = 0; d < 4 && !open; d++) {
                            int nx = x + dx[d], nz = z + dz[d];
                            if (nx < 0 || nz < 0 || nx >= W || nz >= H) { open = true; break; }
                            int n = nz * W + nx;
                            open = y > ground[n] || (y >= lo[n] && y <= hi[n]);
                        }
                        if (open && start == Integer.MIN_VALUE) start = y;
                        if (start != Integer.MIN_VALUE) {
                            if (open) end = y;
                            else break;
                        }
                    }
                    int nl = start, nh = end;
                    if (start == Integer.MIN_VALUE || nh < nl + 1) { nl = Integer.MAX_VALUE; nh = Integer.MIN_VALUE; }
                    if (nl != lo[c] || nh != hi[c]) {
                        lo[c] = nl;
                        hi[c] = nh;
                        changed = true;
                    }
                }
            }
            if (!changed) break;
        }
        for (int z = 1; z < H - 1; z++) {
            for (int x = 1; x < W - 1; x++) {
                int c = z * W + x;
                if (lo[c] > hi[c]) continue;
                boolean held = false;
                for (int d = 0; d < 4 && !held; d++) {
                    int n = (z + dz[d]) * W + x + dx[d];
                    for (int y = hi[c] + 1; y <= ground[c] && !held; y++) held = y <= ground[n] && !(y >= lo[n] && y <= hi[n]);
                }
                if (!held) {
                    lo[c] = Integer.MAX_VALUE;
                    hi[c] = Integer.MIN_VALUE;
                }
            }
        }
    }

    /*
     * Lip boulders (2026-11-19 .. 11-20) are gone: rock columns on a
     * checkerboard in the last 3 blocks before each tall step, one block out
     * of the water, to break the curtain into streams (the user: "add some
     * blocks to the final streches"). In game they stood as stone stubs in
     * the stream and, seen from below, as rock pillars down the whole fall
     * (the user: "these weird protrusions of the river ground out look very
     * bad, you can remove them"). The cove's wobbling rim and the grotto
     * behind the curtain (step 5c) break the bar shape instead.
     */

    /**
     * True if nothing would feed falling water in channel column (lx, lz)
     * below a step of a fall into the sea: none of its 4 neighbours is
     * channel water at the level above. Minecraft feeds flowing water only
     * from those 4 sides, so a curtain fed only diagonally at the corner of a
     * V-shaped step would hang in the air (seed 0, 6 of them round 9 falls
     * before this test).
     */
    private boolean curtainBlocked(RiverNetwork.Edge e, double lx, double lz, int above) {
        if (!net.plunges(e.a)) return false;
        double[][] side = {{lx - 1, lz}, {lx + 1, lz}, {lx, lz - 1}, {lx, lz + 1}};
        for (double[] b : side) {
            if (e.levelAt(b[0], b[1]) != above) continue;                     // not the water above the step
            double d = e.project(b[0], b[1]);
            if (d > e.wa + (e.wb - e.wa) * e.projT) continue;                 // a bank, not the channel
            return false;                                                     // open water feeds it
        }
        return true;
    }

    /** Weight of a lift at s blocks from its water: 1 within FLOOR_FLAT, 0 from FLOOR_REACH. */
    private static double liftWeight(double s) {
        return 1.0 - smoothstep(FLOOR_FLAT, FLOOR_REACH, s);
    }

    /**
     * A carving's base after the lifts of the water near the column: each lift
     * whose level is above the base raises it by its weight's share of the
     * difference, but beyond FLOOR_FLAT never higher than its level less wall
     * blocks per block (dist: the column's distance from that water; wall: the
     * slope of a straight valley wall at the column, bankSlope / carve size);
     * the highest wins.
     *
     * Why the wall limit (2026-11-19): the weight alone held 84 % of the
     * difference 10 blocks away. Down a creek that steps downhill, the higher
     * water upstream (the same creek a few blocks back) then held the lower
     * reach's valley up, the walls were never carved and the creek ran in a
     * trench (the user, screenshot, seed -7474246125166887843 at 45, -82:
     * water y 120 under natural ground 126, carve size 0.86: ground 1 block
     * from the water 3.2 above it on average, 4+ in a third of the columns).
     * A lift falling like the valley's own wall still keeps every water's
     * banks (FLOOR_FLAT) and lets the ground fall away from them as the
     * valley would; and since it only ever lowers a lift, nothing ends
     * abruptly where it did not before.
     */
    private static double lifted(double base, double[] level, double[] weight, double[] dist, int n, double wall) {
        double b = base;
        for (int i = 0; i < n; i++) {
            if (level[i] <= base) continue;
            double v = Math.min(base + (level[i] - base) * weight[i], level[i] - wall * Math.max(0, dist[i] - FLOOR_FLAT));
            // Pulled down towards lower water the column belongs to (lowerPull),
            // never within the higher water's own banks.
            v += (lowerPull(v, level[i], dist[i], level, weight, dist, n) - v) * smoothstep(FLOOR_FLAT, FLOOR_FLAT + PULL_IN, dist[i]);
            if (v > b) b = v;
        }
        return b;
    }

    /**
     * A ground height v held up by water at level `high`, pulled down towards
     * lower water near the same column (river or lake, from the lift list):
     * each water lower than `high` by LIFT_GAP or more pulls v towards its
     * level by its weight (liftWeight: 1 within FLOOR_FLAT of it, 0 at
     * FLOOR_REACH); the strongest pull (the lowest result) wins.
     *
     * Why: below a fall the higher water upstream held the lower river's
     * ground up, by its lift (a share of the difference) and its levee (a 1:1
     * slope from its bank, 23 blocks of it under a fall that high): the river
     * ran 10 blocks under its banks (the user, seed 0 at 273 -833: "the river
     * after the waterfall is all the way at the bottom with huge walls
     * surrounding it"). With the pull, beside the lower river its own banks
     * rule. Callers apply it only past FLOOR_FLAT + PULL_IN blocks from the
     * higher water, whose own banks hold it.
     *
     * Continuous: the gap counts in over LIFT_GAP_SOFT blocks, and the
     * strongest pull is a minimum of continuous terms. The first version took
     * the single heaviest water past a hard 3-block gap, and the choice jumped
     * between columns where step levels or weights crossed: lone columns 4-6
     * blocks above their neighbours beside a lake's outlet cascade (seed 0 at
     * 1169 -2014). A weighted mean of the lower waters was rejected: a far,
     * low water would drag the result under a nearer one's banks.
     */
    private static double lowerPull(double v, double high, double dHigh, double[] level, double[] weight, double[] dist, int n) {
        double out = v;
        for (int j = 0; j < n; j++) {
            // Only where the column lies nearer the lower water than the higher
            // (PULL_SIDE either way): beside the river above a fall to the sea's
            // level the pull cut the land down to the lower water, and the
            // river ran out to its lip on a ridge 8-15 blocks over it (the user,
            // seed 2 at -2442 1001: "the river using a bridge to reach the ocean").
            double gate = weight[j] * smoothstep(LIFT_GAP - LIFT_GAP_SOFT, LIFT_GAP, high - level[j])
                * smoothstep(-PULL_SIDE, PULL_SIDE, dHigh - dist[j]);
            if (gate <= 0) continue;
            double t = v + (Math.min(v, level[j]) - v) * gate;
            if (t < out) out = t;
        }
        return out;
    }

    /**
     * Water LIFT_GAP blocks or more below another counts fully as lower for
     * lowerPull, coming in over LIFT_GAP_SOFT blocks before that (so a column
     * between two waters LIFT_GAP apart sees no jump); the pull comes in from
     * FLOOR_FLAT to FLOOR_FLAT + PULL_IN blocks from the higher water (its
     * banks, which hold it, are never pulled).
     */
    static final double LIFT_GAP = 3.0, LIFT_GAP_SOFT = 2.0, PULL_IN = 6.0, PULL_SIDE = 3.0;

    /** Carved ground below a fall into the sea becomes sea (step 5): lowered by COVE_DROP from COVE_LOW_0 up, easing out by COVE_LOW_1 blocks above the sea. */
    /**
     * A distributary's bank (step 5a): DIST_BANK_W_0 .. _1 wide (blocks from the
     * water; noise of wavelength DIST_BANK_WAVE), its top flush with the water
     * (DIST_BANK_TOP over the sea's level: dry ground in the water's top layer;
     * 1.3, a block over it, at first), stopping this far short of the
     * channel's end. The width: noise (3 octaves, contrast DIST_BANK_CONTRAST)
     * squared, so mostly near DIST_BANK_W_0 with wide stretches up to _1 (the
     * user: "the banks of the talons gotta be even more random (up to 10
     * blocks wide)"; 2-4 blocks, 20-block noise, before).
     */
    // (14-block noise at first: the wide stretches stood out as saw teeth.)
    // (2 .. 10 until the user: "make them go from 5 to 10".)
    static final double DIST_BANK_W_0 = 5.0, DIST_BANK_W_1 = 10.0, DIST_BANK_WAVE = 28.0, DIST_BANK_CONTRAST = 1.1,
        DIST_BANK_TOP = 0.3, DIST_BANK_OPEN = 2.0;
    static final double COVE_DROP = 6.0, COVE_LOW_0 = 3.0, COVE_LOW_1 = 5.0, COVE_CARVED_0 = 2.0, COVE_CARVED_1 = 5.0,
        COVE_NATURAL = 1.0, COVE_FLOOR = 3.0;
    /** A river edge at the sea's level counts as at its mouth (nearMouth) if the sea lies at most this many edges downstream. */
    static final int MOUTH_EDGES = 5;   // 3 until falls could move up from the coast (RiverNetwork.lowerRidgeMouths)
    /**
     * How far the river of edge e (at the sea's level at its end) last stepped down to
     * that level: its own last step if it has one, else that of the first edge upstream
     * (main donors, at most MOUTH_EDGES) still above the sea's level; 0 if none is found.
     */
    double mouthHead(RiverNetwork.Edge e, RiverNetwork.Edge tmp) {
        if (e.la > 0) return e.lips <= 1 ? e.la : e.stepLevel(e.lips - 2);
        int u = e.a;
        for (int s = 0; s < MOUTH_EDGES; s++) {
            u = net.mainDonor[u];
            if (u < 0 || !net.hasEdge(u)) return 0;
            net.edge(u, tmp);
            if (tmp.la > 0) return tmp.lips <= 1 ? tmp.la : tmp.stepLevel(tmp.lips - 2);
        }
        return 0;
    }

    /** ... and low ground there with natural sea this many blocks off (any of the 4 sides) is a sliver: it floods too. */
    static final double COVE_SLIVER = 2.0;

    /**
     * One lake: integer level, its exact water columns (bitset over the block
     * box bx0, bz0, bw x bh) and the distance in blocks from every column of a
     * box pondReach() larger to its water (dist, over dx0, dz0, dw x dh; at
     * most pondReach() + 1).
     */
    private record DLake(int level, int bx0, int bz0, int bw, int bh, java.util.BitSet water,
                         int dx0, int dz0, int dw, int dh, byte[] dist) {
        boolean covers(int x, int z) {
            int i = x - bx0, j = z - bz0;
            return i >= 0 && j >= 0 && i < bw && j < bh && water.get(j * bw + i);
        }

        int distance(int x, int z) {
            int i = x - dx0, j = z - dz0;
            return i >= 0 && j >= 0 && i < dw && j < dh ? dist[j * dw + i] & 0xFF : Integer.MAX_VALUE;
        }
    }

    /**
     * How far around its water (blocks) each lake in a hollow keeps
     * distances: for the cave shield, and as far as its carved shores reach.
     */
    private int pondReach() {
        return Math.min(250, Math.max(SHIELD_REACH, (int) Math.ceil(p.valleyRadius) + 1));
    }

    /** A lake distance as the cave shield sees it: anything beyond SHIELD_REACH is SHIELD_REACH + 1. */
    private static int shieldDistance(int d) {
        return d == Integer.MAX_VALUE ? d : Math.min(d, SHIELD_REACH + 1);
    }

    /** The lakes in hollows whose distance fields overlap the block rectangle [x0, x0 + w) x [z0, z0 + h). */
    private java.util.List<DLake> depressionLakesNear(int x0, int z0, int w, int h) {
        if (p.depressionLakes <= 0) return java.util.List.of();
        java.util.List<DLake> out = new java.util.ArrayList<>();
        int reach = DLAKE_MARGIN + pondReach();
        for (int cz = Math.floorDiv(z0 - reach, DLAKE_CELL); cz <= Math.floorDiv(z0 + h - 1 + reach, DLAKE_CELL); cz++) {
            for (int cx = Math.floorDiv(x0 - reach, DLAKE_CELL); cx <= Math.floorDiv(x0 + w - 1 + reach, DLAKE_CELL); cx++) {
                for (DLake l : lakesOf(cx, cz)) {
                    if (l.dx0() < x0 + w && l.dx0() + l.dw() > x0 && l.dz0() < z0 + h && l.dz0() + l.dh() > z0) out.add(l);
                }
            }
        }
        return out;
    }

    /** Diagnostics for tools: water columns of every depression lake found so far, with its level and box. */
    public java.util.List<int[]> depressionLakeList() {
        java.util.List<int[]> out = new java.util.ArrayList<>();
        for (java.util.List<DLake> l : dlakes.values()) for (DLake d : l) out.add(new int[] {d.water().cardinality(), d.level(), d.bx0(), d.bz0(), d.bw(), d.bh()});
        return out;
    }

    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.List<DLake>> dlakes = new java.util.concurrent.ConcurrentHashMap<>();

    private java.util.List<DLake> lakesOf(int cellX, int cellZ) {
        Long key = ((long) cellX << 32) ^ (cellZ & 0xffffffffL);
        java.util.List<DLake> l = dlakes.get(key);
        if (l == null) {
            l = findLakes(cellX, cellZ);          // pure function of the cell: racing threads agree
            dlakes.putIfAbsent(key, l);
        }
        return l;
    }

    /** Level of the depression lake covering block column (x, z), or NONE. */
    private int depressionLakeLevel(int x, int z) {
        for (int cz = Math.floorDiv(z - DLAKE_MARGIN, DLAKE_CELL); cz <= Math.floorDiv(z + DLAKE_MARGIN, DLAKE_CELL); cz++) {
            for (int cx = Math.floorDiv(x - DLAKE_MARGIN, DLAKE_CELL); cx <= Math.floorDiv(x + DLAKE_MARGIN, DLAKE_CELL); cx++) {
                for (DLake l : lakesOf(cx, cz)) {
                    if (l.covers(x, z)) return l.level();
                }
            }
        }
        return SealPass.NONE;
    }

    /** Level of the depression lake whose water covers the column, or NONE. */
    private int depressionLevel(double wx, double wz, double g) {
        int x = (int) Math.floor(wx), z = (int) Math.floor(wz);
        for (int cz = Math.floorDiv(z - DLAKE_MARGIN, DLAKE_CELL); cz <= Math.floorDiv(z + DLAKE_MARGIN, DLAKE_CELL); cz++) {
            for (int cx = Math.floorDiv(x - DLAKE_MARGIN, DLAKE_CELL); cx <= Math.floorDiv(x + DLAKE_MARGIN, DLAKE_CELL); cx++) {
                for (DLake l : lakesOf(cx, cz)) {
                    if (l.covers(x, z) && g < l.level()) return l.level();
                }
            }
        }
        return SealPass.NONE;
    }

    /**
     * Distance in blocks from a block column to the water of the nearest lake in
     * a natural hollow (0 in the water), or Integer.MAX_VALUE if none is within
     * SHIELD_REACH. Used for the cave shield and for the river biome over lakes.
     */
    public int depressionLakeDistance(int x, int z) {
        int best = Integer.MAX_VALUE, reach = DLAKE_MARGIN + SHIELD_REACH;
        for (int cz = Math.floorDiv(z - reach, DLAKE_CELL); cz <= Math.floorDiv(z + reach, DLAKE_CELL); cz++) {
            for (int cx = Math.floorDiv(x - reach, DLAKE_CELL); cx <= Math.floorDiv(x + reach, DLAKE_CELL); cx++) {
                for (DLake l : lakesOf(cx, cz)) best = Math.min(best, shieldDistance(l.distance(x, z)));
            }
        }
        return best;
    }

    /**
     * The lakes of one cell. The natural ground (no river carving, full
     * detail) is sampled every DLAKE_RES blocks over the cell's window and
     * "filled with rain" from the window's edge inwards (priority flood, 4
     * neighbours, as water flows): every cell ends at the level water there
     * could reach. Connected cells filled above their ground form a hollow.
     * Water then runs downhill on that filled surface; the cells draining
     * through a hollow are its inflow; times the wetness there, the water
     * arriving. A hollow with at least DLAKE_MIN_INFLOW of water holds a lake
     * covering about DLAKE_AREA_SHARE x wetness of it, at most up to the
     * hollow's spill level (minus DLAKE_FREEBOARD). Kept if it belongs to this cell,
     * holds at least half a block of water, lies above sea level and is clear
     * of river valleys, node lakes and the sea.
     */
    private java.util.List<DLake> findLakes(int cellX, int cellZ) {
        if (p.depressionLakes <= 0) return java.util.List.of();
        final int g = (DLAKE_CELL + 2 * DLAKE_MARGIN) / DLAKE_RES, n = g * g;
        int ogx = Math.floorDiv(cellX * DLAKE_CELL - DLAKE_MARGIN, DLAKE_RES), ogz = Math.floorDiv(cellZ * DLAKE_CELL - DLAKE_MARGIN, DLAKE_RES);
        double[] ts = new double[3], ground = new double[n], fill = new double[n];
        for (int j = 0; j < g; j++) {
            for (int i = 0; i < g; i++) {
                terrain.sample((ogx + i + 0.5) * DLAKE_RES, (ogz + j + 0.5) * DLAKE_RES, ts);
                ground[j * g + i] = ts[TerrainSource.BASE] + ts[TerrainSource.DETAIL];
            }
        }
        // Priority flood from the window edge (remembering where each cell was reached from).
        boolean[] closed = new boolean[n];
        int[] heap = new int[n], parent = new int[n], order = new int[n];
        java.util.Arrays.fill(parent, -1);
        int size = 0, popped = 0;
        for (int c = 0; c < n; c++) {
            int i = c % g, j = c / g;
            if (i == 0 || j == 0 || i == g - 1 || j == g - 1) {
                closed[c] = true;
                fill[c] = ground[c];
                size = heapPush(heap, size, c, fill);
            }
        }
        while (size > 0) {
            int c = heap[0];
            size = heapPop(heap, size, fill);
            order[popped++] = c;
            int i = c % g, j = c / g;
            for (int k = 0; k < 4; k++) {
                int ni = i + (k == 0 ? 1 : k == 1 ? -1 : 0), nj = j + (k == 2 ? 1 : k == 3 ? -1 : 0);
                if (ni < 0 || nj < 0 || ni >= g || nj >= g) continue;
                int nb = nj * g + ni;
                if (closed[nb]) continue;
                closed[nb] = true;
                parent[nb] = c;
                fill[nb] = Math.max(ground[nb], fill[c]);
                size = heapPush(heap, size, nb, fill);
            }
        }
        // Water runs to the lowest neighbour on the filled surface (on flat water,
        // towards the spill along the flood order); accumulate the area it drains.
        int[] acc = new int[n];
        java.util.Arrays.fill(acc, 1);
        for (int q = popped - 1; q >= 0; q--) {
            int c = order[q], i = c % g, j = c / g, to = parent[c];
            double low = fill[c];
            for (int k = 0; k < 4; k++) {
                int ni = i + (k == 0 ? 1 : k == 1 ? -1 : 0), nj = j + (k == 2 ? 1 : k == 3 ? -1 : 0);
                if (ni < 0 || nj < 0 || ni >= g || nj >= g) continue;
                int nb = nj * g + ni;
                if (fill[nb] < low) { low = fill[nb]; to = nb; }
            }
            if (to >= 0) acc[to] += acc[c];
        }
        // Hollows: connected cells filled above their ground, at one fill level.
        java.util.List<DLake> out = new java.util.ArrayList<>();
        int[] comp = new int[n];
        java.util.Arrays.fill(comp, -1);
        int[] queue = new int[n];
        for (int c0 = 0; c0 < n; c0++) {
            if (comp[c0] >= 0 || fill[c0] - ground[c0] <= 0.05) continue;
            int head = 0, tail = 0, pit = c0, i0 = g, i1 = -1, j0 = g, j1 = -1;
            queue[tail++] = c0;
            comp[c0] = c0;
            while (head < tail) {
                int c = queue[head++];
                int i = c % g, j = c / g;
                if (ground[c] < ground[pit]) pit = c;
                i0 = Math.min(i0, i); i1 = Math.max(i1, i); j0 = Math.min(j0, j); j1 = Math.max(j1, j);
                for (int k = 0; k < 4; k++) {
                    int ni = i + (k == 0 ? 1 : k == 1 ? -1 : 0), nj = j + (k == 2 ? 1 : k == 3 ? -1 : 0);
                    if (ni < 0 || nj < 0 || ni >= g || nj >= g) continue;
                    int nb = nj * g + ni;
                    if (comp[nb] >= 0 || fill[nb] - ground[nb] <= 0.05 || fill[nb] != fill[c0]) continue;
                    comp[nb] = c0;
                    queue[tail++] = nb;
                }
            }
            int pi = pit % g, pj = pit / g;
            // A lake belongs to the cell holding its lowest point; the others leave it alone.
            if (Math.floorDiv((ogx + pi) * DLAKE_RES, DLAKE_CELL) != cellX || Math.floorDiv((ogz + pj) * DLAKE_RES, DLAKE_CELL) != cellZ) continue;
            // Inflow: everything draining through the cells where the water leaves the hollow.
            long inflow = 0;
            for (int q = 0; q < tail; q++) {
                int c = queue[q];
                if (parent[c] < 0 || comp[parent[c]] != c0) inflow += acc[c];
            }
            // How wet the place is (RiverNetwork.wetness: 1 = the land's average
            // runoff, 0 = nothing runs off): the water arriving is the ground
            // draining into the hollow times that.
            int pitX = (ogx + pi) * DLAKE_RES + DLAKE_RES / 2, pitZ = (ogz + pj) * DLAKE_RES + DLAKE_RES / 2;
            double wet = net.wetnessAt(pitX + 0.5 - originX, pitZ + 0.5 - originZ);
            double arriving = inflow * wet;
            // Water balance: a lake grows until what it loses over its surface matches
            // what flows in, at most up to the hollow's rim. At average wetness that
            // is DLAKE_AREA_SHARE of the ground draining into it; a wetter place
            // sends more water AND loses less of it over the lake (share times
            // wetness), a drier one less of both. Level: just over the lowest
            // cells making up that area.
            // Only where a good deal of water collects (scaled by lake_frequency).
            if (arriving * p.depressionLakes < DLAKE_MIN_INFLOW) continue;
            int cells = (int) Math.min(tail, Math.floor(arriving * wet * DLAKE_AREA_SHARE * p.depressionLakes));
            if (cells < 1) continue;
            double[] gs = new double[tail];
            for (int q = 0; q < tail; q++) gs[q] = ground[queue[q]];
            java.util.Arrays.sort(gs);
            double top = fill[pit] - DLAKE_FREEBOARD;
            int level = (int) Math.floor(Math.min(top, cells == tail ? top : gs[cells - 1] + 1.0));
            if (level < 2 || ground[pit] > level - 0.5) continue;          // above sea level, and some water at all
            // Box around the hollow plus one grid cell, world blocks.
            int bx0 = (ogx + i0 - 1) * DLAKE_RES, bz0 = (ogz + j0 - 1) * DLAKE_RES;
            int bw = (i1 - i0 + 3) * DLAKE_RES, bh = (j1 - j0 + 3) * DLAKE_RES;
            if (!clearOfWater(bx0, bz0, bw, bh)) continue;
            // Exact water: block by block from the lowest point, every column of ground
            // below the level that water can reach (4 neighbours). If it can reach the
            // box edge, the grid missed a gap in the rim: one block lower, or no lake.
            for (int lv = level; lv >= Math.max(2, level - 2); lv--) {
                java.util.BitSet water = floodBlocks(lv, pitX, pitZ, bx0, bz0, bw, bh, ts);
                if (water != null) {
                    if (!water.isEmpty()) out.add(withDistances(lv, bx0, bz0, bw, bh, water, pondReach()));
                    break;
                }
            }
        }
        return out;
    }

    /** Builds a lake with its distance field (two-pass 3-4 chamfer, in blocks, up to r + 1, over its box plus r). */
    private static DLake withDistances(int level, int bx0, int bz0, int bw, int bh, java.util.BitSet water, int r) {
        int dw = bw + 2 * r, dh = bh + 2 * r, big = 3 * (r + 2);
        int[] d = new int[dw * dh];
        for (int j = 0; j < dh; j++) {
            for (int i = 0; i < dw; i++) {
                int wi = i - r, wj = j - r;
                boolean wet = wi >= 0 && wj >= 0 && wi < bw && wj < bh && water.get(wj * bw + wi);
                d[j * dw + i] = wet ? 0 : big;
            }
        }
        for (int j = 0; j < dh; j++) {
            for (int i = 0; i < dw; i++) {
                int c = j * dw + i, v = d[c];
                if (i > 0) v = Math.min(v, d[c - 1] + 3);
                if (j > 0) {
                    v = Math.min(v, d[c - dw] + 3);
                    if (i > 0) v = Math.min(v, d[c - dw - 1] + 4);
                    if (i < dw - 1) v = Math.min(v, d[c - dw + 1] + 4);
                }
                d[c] = v;
            }
        }
        byte[] dist = new byte[dw * dh];
        for (int j = dh - 1; j >= 0; j--) {
            for (int i = dw - 1; i >= 0; i--) {
                int c = j * dw + i, v = d[c];
                if (i < dw - 1) v = Math.min(v, d[c + 1] + 3);
                if (j < dh - 1) {
                    v = Math.min(v, d[c + dw] + 3);
                    if (i < dw - 1) v = Math.min(v, d[c + dw + 1] + 4);
                    if (i > 0) v = Math.min(v, d[c + dw - 1] + 4);
                }
                d[c] = v;
                dist[c] = (byte) Math.min(r + 1, (v + 1) / 3);
            }
        }
        return new DLake(level, bx0, bz0, bw, bh, water, bx0 - r, bz0 - r, dw, dh, dist);
    }
    /**
     * The columns that water at level lv reaches from (x0, z0): connected (4
     * neighbours) columns of natural ground below lv, inside the box. Empty if
     * the start is not below lv; null if the water reaches the box's edge (it
     * would spill out).
     */
    private java.util.BitSet floodBlocks(int lv, int x0, int z0, int bx0, int bz0, int bw, int bh, double[] ts) {
        java.util.BitSet water = new java.util.BitSet(bw * bh), seen = new java.util.BitSet(bw * bh);
        if (pondGround(natural(x0, z0, ts), lv, bx0, bz0, bw, bh, x0, z0) >= lv) return water;
        int[] queue = new int[bw * bh];
        int head = 0, tail = 0, s = (z0 - bz0) * bw + (x0 - bx0);
        queue[tail++] = s;
        seen.set(s);
        water.set(s);
        while (head < tail) {
            int c = queue[head++], i = c % bw, j = c / bw;
            for (int k = 0; k < 4; k++) {
                int ni = i + (k == 0 ? 1 : k == 1 ? -1 : 0), nj = j + (k == 2 ? 1 : k == 3 ? -1 : 0);
                if (ni < 0 || nj < 0 || ni >= bw || nj >= bh) return null;          // reached the edge: spills
                int nb = nj * bw + ni;
                if (seen.get(nb)) continue;
                seen.set(nb);
                int x = bx0 + ni, z = bz0 + nj;
                if (pondGround(natural(x, z, ts), lv, bx0, bz0, bw, bh, x, z) >= lv) continue;   // rim: dry ground at or above the level
                water.set(nb);
                queue[tail++] = nb;
            }
        }
        return water;
    }

    /** Natural ground (no river carving, full detail) at the centre of a block column. */
    private double natural(int x, int z, double[] ts) {
        terrain.sample(x + 0.5, z + 0.5, ts);
        return ts[TerrainSource.BASE] + ts[TerrainSource.DETAIL];
    }

    /**
     * True if a box (world blocks) keeps clear of river valleys (DLAKE_CLEARANCE
     * from every channel, plus a block), of node lakes and of the sea.
     */
    private boolean clearOfWater(double bx, double bz, double bw, double bh) {
        double lx = bx - originX, lz = bz - originZ, cx = lx + bw / 2, cz = lz + bh / 2, half = 0.5 * Math.hypot(bw, bh);
        double need = DLAKE_CLEARANCE + half + 1;
        int reach = (int) Math.ceil((need + 1.6 * net.maxHalfWidth) / net.cellSize) + 2;
        int ni = (int) Math.floor(cx / net.cellSize), nj = (int) Math.floor(cz / net.cellSize);
        int near = (int) Math.ceil(half / net.cellSize) + 2;
        for (int dj = -reach; dj <= reach; dj++) {
            for (int di = -reach; di <= reach; di++) {
                int i = ni + di, j = nj + dj;
                if (i < 0 || j < 0 || i >= net.w || j >= net.h) return false;
                int c = j * net.w + i;
                if ((net.flow.isOcean(c) || net.lakeId[c] >= 0) && Math.abs(di) <= near && Math.abs(dj) <= near) return false;
                if (!net.hasEdge(c)) continue;
                int rc = net.flow.receiver[c];
                double d = net.centreLineDistance(c, cx, cz) - 1.6 * Math.max(net.halfWidth[c], net.halfWidth[rc]);
                if (d < need) return false;
            }
        }
        for (int s = 0; s < net.sidePieces(); s++) {                                    // side channels of split rivers
            if (!net.sidePieceNear(s, cx, cz, cx, cz, need + 1.6 * net.sideHalfWidth(s))) continue;
            if (net.sideCentreLineDistance(s, cx, cz) - 1.6 * net.sideHalfWidth(s) < need) return false;
        }
        return true;
    }

    /** Binary min-heap on indices, keyed by key[], ties by index (deterministic). */
    private static int heapPush(int[] heap, int size, int v, double[] key) {
        int i = size++;
        heap[i] = v;
        while (i > 0) {
            int parent = (i - 1) >> 1;
            if (!less(heap[i], heap[parent], key)) break;
            int tmp = heap[i]; heap[i] = heap[parent]; heap[parent] = tmp;
            i = parent;
        }
        return size;
    }

    private static int heapPop(int[] heap, int size, double[] key) {
        heap[0] = heap[--size];
        int i = 0;
        while (true) {
            int l = 2 * i + 1, r = l + 1, m = i;
            if (l < size && less(heap[l], heap[m], key)) m = l;
            if (r < size && less(heap[r], heap[m], key)) m = r;
            if (m == i) break;
            int tmp = heap[i]; heap[i] = heap[m]; heap[m] = tmp;
            i = m;
        }
        return size;
    }

    private static boolean less(int a, int b, double[] key) {
        return key[a] < key[b] || (key[a] == key[b] && a < b);
    }
    private int clampY(int y) {
        return y < p.minGroundY ? p.minGroundY : (y > p.maxGroundY ? p.maxGroundY : y);
    }


    /**
     * Waterfalls among the edges: lipFrame[k] for a fall into the sea (the
     * lip of its last step, {x, z, dx, dz, half width}, grid-local), inFall[k]
     * for the tallest step of INLAND_FALL_MIN+ blocks of another edge ({x, z,
     * dx, dz, lower level, drop, half width}); null for other edges. See
     * rasterize (the comments there) and falls.
     */
    private void fallFrames(ArrayList<RiverNetwork.Edge> edges, double[][] lipFrame, double[][] inFall) {
        RiverNetwork.Edge nextEdge = new RiverNetwork.Edge();   // scratch: the edge below, for a last step's room
        for (int k = 0; k < edges.size(); k++) {
            RiverNetwork.Edge e = edges.get(k);
            if (e.lips == 0) continue;
            if (net.plunges(e.a)) {
                lipFrame[k] = new double[5];
                net.curvePoint(e.a, e.stepT(e.lips - 1), lipFrame[k]);
                lipFrame[k][4] = halfWidthAt(e, e.stepT(e.lips - 1));
                continue;
            }
            // Not the upper steps of a fall into the sea down Coast's ledges (the
            // stairs): there the edge below falls into the sea, and the inland
            // pool, shelf and lowered banks cut into the ledge and left a spike
            // of rock standing in the water (the user: seed 0 at -3419 684, "a
            // seemingly circular stone pilar shape has risen off the floor").
            // Nor a stream coming down to sea level by steps on its way to the
            // sea (seed 0 at -3419 684: one edge 22 -> 15 -> 7 -> 0, not a plunge,
            // as it reaches the sea further on). Its pool at 7 lay on a beach
            // 1-3 blocks high, and the rim that holds a pool built a round wall
            // 7 high round it: the "circular stone pillar".
            // Since 2026-11-21 an edge reaching the sea's level does get a pool
            // under its step TO the sea's level (only that one): below it the
            // river's valley floods into an inlet (step 5), so the pool, cut
            // below the sea with no rim or shelf, joins the sea (the user, seed
            // 2 at -2442 1001: such falls had "no impact lake").
            boolean toSea = e.lb <= 0;
            if (e.b >= 0 && net.hasEdge(e.b) && net.plunges(e.b)) continue;
            // Only a step followed by a stretch long enough to hold its pool (1.5
            // radii + 2 blocks before the next step or the edge's end): in a
            // cascade (seed 0 at 272 -850: 47 -> 37 -> 35 -> 33 two blocks apart)
            // the pool at 37 lay in scraps beside the next steps, the fall missed
            // it, and its dry shelf looked like an empty notch.
            // The last step's stretch goes on past node B along the next edge, at
            // the same level, up to that edge's first step: a cascade ending at
            // its edge's end (seed 0 at 273 -833: 47 -> ... -> 32 -> 24, the 8
            // block fall 2.4 blocks before node B) had no room on its own edge
            // and got no pool at all ("there is no impact lake"). Only the next
            // edge's stretch is counted, not further ones: a pool reaching two
            // edges on would sit across a bend the fall never points at.
            double after = 0;
            if (e.b >= 0 && net.hasEdge(e.b)) {
                net.edge(e.b, nextEdge);
                if (nextEdge.la == e.lb) after = (nextEdge.lips > 0 ? nextEdge.stepT(0) : 1.0) * nextEdge.arcLen;
            }
            int bestStep = -1, bestDrop = 0;
            for (int s = 0; s < e.lips; s++) {
                if (toSea && e.stepLevel(s) > 0) continue;
                int drop = (s == 0 ? e.la : e.stepLevel(s - 1)) - e.stepLevel(s);
                double room = s + 1 < e.lips ? (e.stepT(s + 1) - e.stepT(s)) * e.arcLen
                    : (1.0 - e.stepT(s)) * e.arcLen + after;
                double r = Math.min(net.cellSize, 2.0 + INLAND_POOL_R_PER * drop);
                // (A fall to the sea's level needs no room: its pool opens into
                // the inlet and the sea beyond.)
                if (drop >= INLAND_FALL_MIN && drop > bestDrop && (toSea || room >= 1.5 * r + 2.0)) { bestDrop = drop; bestStep = s; }
            }
            if (bestStep < 0) continue;
            inFall[k] = new double[7];
            net.curvePoint(e.a, e.stepT(bestStep), inFall[k]);
            inFall[k][4] = e.stepLevel(bestStep);
            inFall[k][5] = bestDrop;
            inFall[k][6] = halfWidthAt(e, e.stepT(bestStep));
        }
    }

    /** Half width of edge e at t (0 at A, 1 at B). */
    private static double halfWidthAt(RiverNetwork.Edge e, double t) {
        return e.wa + (e.wb - e.wa) * t;
    }

    /**
     * Waterfalls whose impact lies in blocks [x0, x0+w) x [z0, z0+h): per
     * fall {x, z, dx, dz, water y, drop, width}, world blocks: where the
     * water lands (a block past the lip, in the stream's direction there),
     * the absolute y of the water it lands in (the sea, or the lower river's
     * still level), the height of the fall and the river's full width at
     * the lip. Falls into the sea and inland falls of INLAND_FALL_MIN+
     * blocks, as rasterize finds them. See core.terrain.FallBlast.
     */
    public java.util.List<double[]> falls(int x0, int z0, int w, int h) {
        ArrayList<RiverNetwork.Edge> edges = collectEdges(x0 - originX, z0 - originZ, w, h);
        int ne = edges.size();
        double[][] lipFrame = new double[ne][], inFall = new double[ne][];
        fallFrames(edges, lipFrame, inFall);
        java.util.List<double[]> out = new ArrayList<>();
        for (int k = 0; k < ne; k++) {
            RiverNetwork.Edge e = edges.get(k);
            double[] f;
            double level, drop, hw;
            if (lipFrame[k] != null) {
                f = lipFrame[k];
                level = 0;
                drop = e.lips == 1 ? e.la : e.stepLevel(e.lips - 2);
                hw = f[4];
            } else if (inFall[k] != null) {
                f = inFall[k];
                level = f[4];
                drop = f[5];
                hw = f[6];
            } else continue;
            if (drop < 2) continue;
            double x = originX + f[0] + f[2] * FALL_IMPACT, z = originZ + f[1] + f[3] * FALL_IMPACT;
            if (x < x0 || x >= x0 + w || z < z0 || z >= z0 + h) continue;
            out.add(new double[] {x, z, f[2], f[3], p.seaTopY + level, drop, 2 * hw});
        }
        return out;
    }

    /** The water of a fall lands this many blocks past its lip (falls). */
    static final double FALL_IMPACT = 1.0;

    /**
     * All river edges that can influence the given grid-local rectangle. An
     * edge starts at a node's vertex, which lies within one cell of the node
     * centre, and reaches at most 1.5 cells further; add the influence radius.
     */
    private ArrayList<RiverNetwork.Edge> collectEdges(double lx0, double lz0, int W, int H) {
        ArrayList<RiverNetwork.Edge> list = new ArrayList<>();
        double reach = 1.6 * net.maxHalfWidth + p.valleyRadius + 2 + 2.5 * net.cellSize;
        int i0 = Math.max(0, (int) Math.floor((lx0 - reach) / net.cellSize));
        int i1 = Math.min(net.w - 1, (int) Math.floor((lx0 + W + reach) / net.cellSize));
        int j0 = Math.max(0, (int) Math.floor((lz0 - reach) / net.cellSize));
        int j1 = Math.min(net.h - 1, (int) Math.floor((lz0 + H + reach) / net.cellSize));
        for (int j = j0; j <= j1; j++) {
            for (int i = i0; i <= i1; i++) {
                int a = j * net.w + i;
                if (!net.hasEdge(a)) continue;
                RiverNetwork.Edge e = new RiverNetwork.Edge();
                net.edge(a, e);
                if (e.maxX < lx0 || e.minX > lx0 + W || e.maxZ < lz0 || e.minZ > lz0 + H) continue;
                list.add(e);
            }
        }
        // Side channels of split rivers (after the node edges: a fixed order, so
        // ties between edges break the same way in every rectangle).
        for (int s = 0; s < net.sidePieces(); s++) {
            if (!net.sidePieceNear(s, lx0, lz0, lx0 + W, lz0 + H, p.valleyRadius + 2)) continue;
            RiverNetwork.Edge e = new RiverNetwork.Edge();
            net.sideEdge(s, e);
            list.add(e);
        }
        return list;
    }
}
