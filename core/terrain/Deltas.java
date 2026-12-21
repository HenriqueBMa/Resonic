package core.terrain;

import core.rivers.FlowField;
import core.util.Hash;
import core.util.Noise;
import java.util.ArrayList;
import java.util.List;

/**
 * River deltas (the user, 2026-11-21: "build deltas"; their shape depends on
 * "how wave, river or tide dominated they are"). RegionGenerator calls build
 * after the lake basins, before Coast.clearSea and the final routing: land is
 * added to the sea in front of each big river mouth, at node resolution, so
 * the final routing carries the river across it and every later step (the
 * network, the coast, the blocks) sees it as land.
 *
 * Which mouths: every mouth of the preliminary routing carrying MIN_CREEKS or
 * more creeks' worth of water (the same creek as RiverNetwork.widthDischarge),
 * not on a cliff coast (cliff character from DeltaScore.CLIFF_MIN: there
 * rivers fall into the sea), largest first. DeltaScore gives its river, wave
 * and tide shares, and the delta is a blend of three shapes weighted by them
 * (land where the blend reaches a half):
 *  - RIVER (bird's foot, the Mississippi): a small lobe at the mouth and 2-4
 *    long fingers fanning out up to FINGER_SPREAD either side;
 *  - WAVE (cuspate, the Nile, the Sao Francisco): one smooth, short, wide
 *    lobe, pointed at the river;
 *  - TIDE (the Ganges-Brahmaputra, the Fly): low flats along the coast either
 *    side of a widening mouth, and 2-4 islands in it, long along the flow;
 *    and (funnel) the river's last reach opened into a fast-widening funnel
 *    with long sandbars in it.
 * Size: LENGTH_PER nodes per doubling of creeks over 3, from LENGTH_MIN, at
 * most LENGTH_MAX (5 creeks: about 3.7 nodes, 60 blocks; 80 creeks: 14, 225;
 * 400 creeks: 20, 320).
 * Features are at least 2 nodes wide: a one-node ridge between sea nodes is
 * smoothed below sea level by the B-spline.
 * Height: just over the sea, highest at the mouth (LAND_TOP base blocks) and
 * falling to LAND_EDGE at the far end, so water runs out across it.
 * Only sea nodes are raised, never the border band (continentalness -0.5 and
 * under) nor within EDGE_KEEP nodes of the region's edge. Raised nodes get
 * continentalness 0.02 (a coast) and cliff character 0, and are marked
 * (kind per node) for the biomes: river, tide and mixed deltas become
 * swamp or mangrove land, wave deltas beach (WorldModel.climate).
 *
 * Not yet: distributary channels (a river crosses its delta in one channel
 * where the routing takes it) and tidal mudflats as blocks.
 */
final class Deltas {
    static final double MIN_CREEKS = 5;
    /** A mouth within this many nodes of a bigger delta's mouth builds no delta of its own (build). */
    static final double MOUTH_MERGE = 3;
    /** The delta's axis: the most open of AXIS_RAYS directions within AXIS_SPREAD (radians) of the river's last step. */
    static final int AXIS_RAYS = 11;
    static final double AXIS_SPREAD = Math.toRadians(75);
    // LENGTH_PER 1.7 and LENGTH_MAX 12 until the user: "multiply the amount of
    // nodes per creek by 50% (so smaller rivers get bigger deltas)", and "let
    // it cap a little higher so super rare 400+ creeks get an amazing delta"
    // (400 creeks: 19.8 nodes; the cap is reached from about 440).
    static final double LENGTH_MIN = 1.8, LENGTH_PER = 2.55, LENGTH_MAX = 20;
    /** Fingers fan out up to this far either side (radians); at most this half width (nodes; 0.07 of the length). */
    static final double FINGER_SPREAD = 1.0, FINGER_W = 0.07, FINGER_SPREAD_MAX = 1.3;
    /** Fingers: 2 below FINGERS_CREEKS creeks, one more per doubling, at most FINGERS_MAX (fingerCount). */
    static final double FINGERS_CREEKS = 8;
    /** Fingers branch off the axis between these shares of the delta's length (finger). */
    static final double BRANCH_MIN = 0.1, BRANCH_MAX = 0.45;
    static final int FINGERS_MAX = 6;
    /** Height (base blocks over the sea) at the mouth at most, at the far end; the land beside the axis stands TROUGH higher. */
    // Under a block, so the river on it is at the sea's level and its
    // distributaries need no steps (1.6 at first: level 1 there). Delta land is
    // exempt from RiverRasterizer's flooding of low ground by river mouths
    // (TerrainSource.deltaLand).
    static final double LAND_TOP = 0.95, LAND_EDGE = 0.4, TROUGH = 0.3;
    static final int EDGE_KEEP = 6;
    /**
     * The delta front: within FRONT_PER x the length + FRONT_MIN nodes of the
     * delta's land the sea floor lies no deeper than FRONT_TOP (base blocks,
     * at the land) down to FRONT_BOTTOM (at the front's edge).
     */
    static final double FRONT_PER = 0.6, FRONT_MIN = 2, FRONT_TOP = 1.5, FRONT_BOTTOM = 6;
    /**
     * The delta's biome zone: sea and land under ZONE_LAND_MAX base blocks
     * within ZONE nodes of its land. (3 nodes and 4 blocks at first, with water
     * up to 5 deep: the user, "the biomes are now spreading too much"; it only
     * has to bridge the gaps beside the delta's land and its river.) 2.5 until
     * the zone was to replace beach along its river: WorldModel's beach reaches
     * land up to about 3 base blocks, and a fringe of it was left.
     */
    static final double ZONE = 1.0, ZONE_LAND_MAX = 3.0;
    /** The zone also follows the delta's river this many nodes up, while its banks stay under ZONE_LAND_MAX. */
    static final int UP_NODES = 4;   // 10 at first: the delta's biome began with the river still deep inland (the user)
    /**
     * Further up its river (at most UP_BEACH_MAX nodes from the mouth) the zone
     * takes beach land (WorldModel: land continentalness under UP_BEACH_CONT
     * gives the coast band) within UP_BEACH_SIDE nodes of the river.
     */
    static final double UP_BEACH_CONT = 0.05;
    static final int UP_BEACH_MAX = 40, UP_BEACH_SIDE = 2;
    /** Closing the delta's inner lagoons: see build. */
    static final double CLOSE_ALONG = 0.6;
    static final int CLOSE_MIN = 5, CLOSE_PASSES = 3;

    /**
     * A delta as built: its river's mouth (world blocks), outflow direction,
     * scores and kind, and the courses of its distributaries: {x0, z0, x1, z1,
     * river share, kind} with the points in blocks from the region's grid
     * origin, from a finger's branch point to its tip (kind 0), or from the
     * mouth down the axis (kind 1, the talon: the main river's own claw);
     * RiverNetwork.computeDistributaries builds the channels.
     */
    record Built(double x, double z, double dirX, double dirZ, DeltaScore score, List<double[]> fingers) {}

    /**
     * Fingers get a distributary when the river's share is at least this: in
     * the most purely river-dominated deltas, the claws and the talon alike
     * (the user: "talons should only appear if river domination is above
     * 0.9"; 0.5 before, with DeltaScore's sharper shares; 0.35 at first: in
     * mixed deltas the fingers are only partly land, and most courses ran
     * into the sea, 18 of 56 proposed).
     */
    static final double FINGER_CHANNEL_SHARE = 0.9;
    /** ... and when the finger turns at least this far from the axis (radians): the river itself runs down the axis. */
    static final double FINGER_CHANNEL_TURN = 0.3;

    /**
     * Adds the deltas to h (final node heights, blocks over sea level), cont and
     * cliffField in place; kind[k] gets the DeltaScore kind of a raised node.
     */
    static List<Built> build(long seed, WorldSettings s, int rx, int rz, int n, float[] h, float[] cont, float[] cliffField,
                             FlowField pre, byte[] kind, byte[] zone) {
        double cell = s.cellSize(), ys = s.yScale;
        double creek = Math.max(s.rivers.minCatchmentCells, s.rivers.minCatchmentBlocks2 / (cell * cell));
        double originX = Region.originOfX(rx, s), originZ = Region.originOfZ(rz, s);
        List<int[]> mouths = new ArrayList<>();
        // Deltas only where the river reaches the open sea (openSea, before any
        // delta): a river into a pocket of sea closed off inland built a delta
        // there, sealedSeas then filled the rest of the pocket, and the river
        // ended in nothing (the user, 2026-12-04, seed 1570472802633882531 at
        // -4191 -24: "many deltas ... are fully enclosed in land ... large rivers
        // fade into nothing while everywhere else they would at least make a lake").
        boolean[] openBefore = openSea(n, h, cont);
        // What the river out of an enclosed sea's lake carries (PlateWorld pockets): the routing here ends
        // the rivers in it as in the sea, and the one out of it to the sea seemed only a creek (the user,
        // 2026-12-15, seed -1822366106 at -1712 57 -1775: "another big river with no delta").
        double[] dis = new double[n * n];
        int[] recv = new int[n * n];
        for (int k = 0; k < n * n; k++) { dis[k] = pre.discharge[k]; recv[k] = pre.receiver[k]; }
        java.util.Map<Integer, int[]> outletWays = new java.util.HashMap<>();
        if (s.inlandSeaLakes) lakeOutlets(n, h, cont, pre, openBefore, dis, recv, outletWays);
        for (int a = 0; a < n * n; a++) {
            if (pre.isOcean(a)) continue;
            int b = recv[a];
            if (b < 0 || !pre.isOcean(b) || dis[a] < MIN_CREEKS * creek || cliffField[a] >= DeltaScore.CLIFF_MIN) continue;
            // A river into a pit of sea a node or two big beside the coast (closed off, but with the open
            // sea just past it) builds its delta out to that sea: the nearest open sea node within
            // MOUTH_REACH (the user, 2026-12-15, seed -1822366106 at -779 64 1126: "there is no delta ... for a
            // very big river"; it ran into a one-node pit two nodes from the sea). A real pocket stays as it was.
            if (!openBefore[b]) b = openNear(n, openBefore, a);
            if (b < 0) continue;
            mouths.add(new int[] {a, b});
        }
        mouths.sort((p, q) -> Double.compare(dis[q[0]], dis[p[0]]));
        List<Built> out = new ArrayList<>();
        List<Run> runs = new ArrayList<>();
        float[] f = new float[n * n];
        List<int[]> builtAt = new ArrayList<>();
        mouths:
        for (int[] mb : mouths) {
            int a = mb[0], b = mb[1];
            int ai = a % n, aj = a / n, bi = b % n, bj = b / n;
            // A mouth beside a bigger one's delta (built first) builds none of its own: its river reaches the sea over
            // that one. Its own way across cut beside the bigger river's took the bigger river with it, along the back
            // of the delta (seed 1609499963358790291 at -1535 -15149: a 5-creek mouth two nodes from a 241-creek one's).
            for (int[] o : builtAt) if (Math.hypot(o[0] - ai, o[1] - aj) <= MOUTH_MERGE) continue mouths;
            double dl = Math.hypot(bi - ai, bj - aj), dx = (bi - ai) / dl, dz = (bj - aj) / dl;
            double u = 0.5 * (ai + bi), v = 0.5 * (aj + bj), creeks = dis[a] / creek;
            // The axis: towards the most open sea within AXIS_SPREAD of the
            // river's last step (its fetch, a little favouring straight on). The
            // last step alone (one of 8 directions) could run along the coast:
            // seed 7's 106-creek tide delta at -1840 1992 was built down the
            // coast over land, and its braid's lanes never reached the sea.
            {
                double a0 = Math.atan2(dz, dx), best = -1, ba = a0;
                for (int r = 0; r < AXIS_RAYS; r++) {
                    double an = a0 - AXIS_SPREAD + 2 * AXIS_SPREAD * r / (AXIS_RAYS - 1);
                    double sc = DeltaScore.fetch(n, pre::isOcean, u, v, Math.cos(an), Math.sin(an)) * (0.6 + 0.4 * Math.cos(an - a0));
                    if (sc > best) { best = sc; ba = an; }                }
                dx = Math.cos(ba);
                dz = Math.sin(ba);
            }
            DeltaScore sc = DeltaScore.score(seed, rx, rz, n, pre::isOcean, u, v, dx, dz, creeks, false);
            double len = Math.min(LENGTH_MAX, LENGTH_MIN + LENGTH_PER * Math.log(creeks / 3.0) / Math.log(2));
            long hs = Hash.of(seed, rx, rz, a);
            int box = (int) Math.ceil(1.4 * len + 3);
            java.util.Arrays.fill(f, 0f);
            boolean any = false;
            for (int j = Math.max(EDGE_KEEP, aj - box); j <= Math.min(n - 1 - EDGE_KEEP, aj + box); j++) {
                for (int i = Math.max(EDGE_KEEP, ai - box); i <= Math.min(n - 1 - EDGE_KEEP, ai + box); i++) {
                    int k = j * n + i;
                    if (!pre.isOcean(k) || cont[k] <= -0.5f) continue;
                    double px = i - u, pz = j - v, along = px * dx + pz * dz, side = -px * dz + pz * dx;
                    double m = sc.riverShare * birdsFoot(along, side, len, hs, creeks) + sc.waveShare * cuspate(along, side, len)
                        + sc.tideShare * tidal(along, side, len, hs);
                    if (m < 0.5) continue;
                    f[k] = (float) m;
                    any = true;
                }
            }
            if (!any) continue;
            // Closed: sea nodes in the inner part of the delta (along up to
            // CLOSE_ALONG of its length) with CLOSE_MIN or more land neighbours
            // (its own or the coast's) become delta land, CLOSE_PASSES times.
            // Between the lobes near the mouth the sea stood as a lagoon open
            // along one side, and the river ran into it before the fingers
            // (the user: "a river dominated delta hit a lake connected to the
            // sea through a large section of it to then split into
            // distributaries"). The bays between the fingers further out stay.
            for (int pass = 0; pass < CLOSE_PASSES; pass++) {
                List<Integer> add = new ArrayList<>();
                for (int j = Math.max(EDGE_KEEP, aj - box); j <= Math.min(n - 1 - EDGE_KEEP, aj + box); j++) {
                    for (int i = Math.max(EDGE_KEEP, ai - box); i <= Math.min(n - 1 - EDGE_KEEP, ai + box); i++) {
                        int k = j * n + i;
                        if (f[k] != 0 || !pre.isOcean(k) || cont[k] <= -0.5f) continue;
                        double along = (i - u) * dx + (j - v) * dz;
                        if (along < 0 || along > CLOSE_ALONG * len) continue;
                        int land = 0;
                        for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                            int q = k + dj * n + di;
                            if ((di != 0 || dj != 0) && (f[q] != 0 || !pre.isOcean(q))) land++;
                        }
                        if (land >= CLOSE_MIN) add.add(k);
                    }
                }
                for (int k : add) f[k] = 0.5f;
            }
            // Sea enclosed by the delta (not reaching the edge of its box through
            // sea nodes) becomes delta land: the staggered fingers closed rings of
            // land round a node or two of sea, a round pond in the delta.
            {
                int bi0 = Math.max(EDGE_KEEP, ai - box), bi1 = Math.min(n - 1 - EDGE_KEEP, ai + box);
                int bj0 = Math.max(EDGE_KEEP, aj - box), bj1 = Math.min(n - 1 - EDGE_KEEP, aj + box);
                int bw = bi1 - bi0 + 1, bh = bj1 - bj0 + 1;
                boolean[] open = new boolean[bw * bh];
                java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
                for (int j = bj0; j <= bj1; j++) for (int i = bi0; i <= bi1; i++) {
                    int k = j * n + i;
                    boolean edge = i == bi0 || i == bi1 || j == bj0 || j == bj1;
                    if (edge && h[k] < 0 && f[k] == 0) { open[(j - bj0) * bw + i - bi0] = true; queue.add(k); }
                }
                while (!queue.isEmpty()) {
                    int k = queue.poll(), i = k % n, j = k / n;
                    for (int d = 0; d < 4; d++) {
                        int ii = i + (d == 0 ? 1 : d == 1 ? -1 : 0), jj = j + (d == 2 ? 1 : d == 3 ? -1 : 0);
                        if (ii < bi0 || ii > bi1 || jj < bj0 || jj > bj1) continue;
                        int q = jj * n + ii, o = (jj - bj0) * bw + ii - bi0;
                        if (open[o] || h[q] >= 0 || f[q] != 0) continue;
                        open[o] = true;
                        queue.add(q);
                    }
                }
                for (int j = bj0; j <= bj1; j++) for (int i = bi0; i <= bi1; i++) {
                    int k = j * n + i;
                    if (h[k] < 0 && f[k] == 0 && !open[(j - bj0) * bw + i - bi0] && cont[k] > -0.5f) f[k] = 0.5f;
                }
            }
            // A tide-dominated delta's braided funnel (see funnel).
            java.util.Map<Integer, Float> funnelGround = new java.util.HashMap<>();
            List<double[]> lanes = new ArrayList<>();
            double g = Noise.smoothstep(FUNNEL_SHARE_0, FUNNEL_SHARE_1, sc.tideShare);
            if (g > 0) funnel(n, h, cont, f, pre, a, u, v, dx, dz, len, g, hs, ys, funnelGround, lanes, s.deltasV2);
            if (s.deltasV2) dropDetached(n, f, pre, funnelGround);
            // A delta only raises its own region's sea, and stopped EDGE_KEEP
            // nodes before the edge, cut off in a straight line (the user,
            // 2026-12-04: "deltas are getting cut by region boundaries"). Its
            // land, with room for its front, must lie inside the region, else
            // no delta at this mouth.
            {
                int keep = Math.max(EDGE_KEEP + 1, (int) Math.ceil(FRONT_PER * len + FRONT_MIN) + 3);
                boolean cut = false;
                for (int k = 0; k < n * n && !cut; k++) {
                    if (f[k] == 0) continue;
                    int i = k % n, j = k / n;
                    cut = i < keep || j < keep || i >= n - keep || j >= n - keep;
                }
                if (cut) continue;
            }
            for (double[] ln : lanes) {                                      // node coords -> blocks from the grid origin
                ln[0] = (ln[0] + 0.5) * cell;
                ln[1] = (ln[1] + 0.5) * cell;
                for (int q = 7; q < ln.length; q++) ln[q] = (ln[q] + 0.5) * cell;
            }
            // Heights: from no higher than the river's last land node (else the
            // water could not get onto its delta and ran round it, seed 2026 at
            // -624 1520) down to LAND_EDGE at the far end, with a shallow trough
            // along the axis so the routing carries the river down the middle.
            double top = Noise.clamp(h[a] / ys, LAND_EDGE + 0.3, LAND_TOP);
            for (int k = 0; k < n * n; k++) {
                if (f[k] == 0) continue;
                int i = k % n, j = k / n;
                double along = (i - u) * dx + (j - v) * dz, side = -(i - u) * dz + (j - v) * dx;
                double t = Noise.clamp(1.0 - along / (len + 1.0), 0, 1);
                double ground = LAND_EDGE + (top - LAND_EDGE) * t + TROUGH * (1.0 - Math.exp(-side * side / 2.0));
                h[k] = (float) (Math.max(h[k], ground * ys));
                cont[k] = Math.max(cont[k], 0.02f);
                cliffField[k] = 0f;
                kind[k] = (byte) sc.kind();
            }
            for (java.util.Map.Entry<Integer, Float> en : funnelGround.entrySet()) h[en.getKey()] = en.getValue();   // the funnel's own
            // Distributaries along the fingers (the same fingers birdsFoot draws).
            // Each course: {x0, z0, x1, z1, river share, 0 finger / 1 talon}.
            // The talon: the main river's own claw, from its mouth on out to
            // sea down the axis (RiverNetwork builds it after the claws).
            List<double[]> fingers = new ArrayList<>();
            if (sc.riverShare >= FINGER_CHANNEL_SHARE) {
                fingers.add(new double[] {(u + 0.5) * cell, (v + 0.5) * cell, (u + dx * len + 0.5) * cell, (v + dz * len + 0.5) * cell, sc.riverShare, 1});
                int count = fingerCount(hs, creeks);
                for (int fi = 0; fi < count; fi++) {
                    double[] fg = finger(hs, fi, count, len);                 // {angle, length, branch point} in (along, side)
                    if (Math.abs(fg[0]) < FINGER_CHANNEL_TURN) continue;
                    double ca = Math.cos(fg[0]), sa = Math.sin(fg[0]);
                    double ex = dx * ca - dz * sa, ez = dz * ca + dx * sa;    // the finger's direction in node space
                    double bu = u + dx * fg[2], bv = v + dz * fg[2];          // its branch point on the axis
                    fingers.add(new double[] {(bu + 0.5) * cell, (bv + 0.5) * cell, (bu + ex * fg[1] + 0.5) * cell, (bv + ez * fg[1] + 0.5) * cell, sc.riverShare, 0});
                }
            }
            fingers.addAll(lanes);                                           // the braid's lanes (kind 2)
            // The delta front (the user: "change the ocean floor and push the
            // ocean biome further"): the sea floor within FRONT of the delta's
            // land rises to FRONT_TOP under the sea, sloping down to FRONT_BOTTOM
            // at its edge (only ever shallower); and the zone round the delta,
            // ZONE nodes of sea and low land, takes the delta's biome
            // (WorldModel.climate), so the ocean biome starts further out.
            List<Integer> landNodes = new ArrayList<>();
            for (int k = 0; k < n * n; k++) if (f[k] != 0) landNodes.add(k);
            double front = FRONT_PER * len + FRONT_MIN;
            for (int j = Math.max(1, aj - box - (int) front); j <= Math.min(n - 2, aj + box + (int) front); j++) {
                for (int i = Math.max(1, ai - box - (int) front); i <= Math.min(n - 2, ai + box + (int) front); i++) {
                    int k = j * n + i;
                    if (f[k] != 0 || cont[k] <= -0.5f) continue;
                    double d = Double.MAX_VALUE;
                    for (int q : landNodes) d = Math.min(d, Math.hypot(q % n - i, q / n - j));
                    if (d <= ZONE && (zone[k] == 0) && (pre.isOcean(k) || h[k] < ZONE_LAND_MAX * ys)) zone[k] = (byte) sc.kind();
                    if (!pre.isOcean(k) || d > front) continue;
                    double floor = -(FRONT_TOP + (FRONT_BOTTOM - FRONT_TOP) * d / front) * ys;
                    if (h[k] < floor) h[k] = (float) floor;
                }
            }
            for (int k : landNodes) zone[k] = (byte) sc.kind();
            // ... and up the delta's river while its banks stay low (UP_NODES,
            // the river's nodes and those within a node of them under
            // ZONE_LAND_MAX): between the delta and the land's own swamps the
            // low banks were coast-band beach (the user, seed 0 at 2434 -636:
            // "a beach in between two swamps").
            // Past UP_NODES, on up the river (at most UP_BEACH_MAX nodes, while
            // the river's own node stays under ZONE_LAND_MAX) only beach land
            // within UP_BEACH_SIDE nodes of it takes the zone: beach that comes
            // close enough to touch the river deep inland (the user, seed 2 at
            // -2000 -949). (Round 53 spread the zone through all the beach it
            // touched: the coast's beach strip is all connected, and the swamp
            // ran 640 blocks along the shore, far from any delta: seed
            // 2559905747845460438 at -580 -1627.)
            for (int c = a, step = 0; c >= 0 && step < UP_BEACH_MAX && h[c] < ZONE_LAND_MAX * ys; step++) {
                int ci = c % n, cj = c / n;
                boolean near = step < UP_NODES;
                int side = near ? 1 : UP_BEACH_SIDE;
                for (int dj = -side; dj <= side; dj++) for (int di = -side; di <= side; di++) {
                    int ii = ci + di, jj = cj + dj;
                    if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                    int q = jj * n + ii;
                    if (zone[q] != 0 || h[q] >= ZONE_LAND_MAX * ys || cont[q] <= -0.5f) continue;
                    if (near || (h[q] >= 0 && cont[q] < UP_BEACH_CONT)) zone[q] = (byte) sc.kind();
                }
                int up = -1;                                              // the donor carrying the most water
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                    int ii = ci + di, jj = cj + dj;
                    if ((di == 0 && dj == 0) || ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                    int q = jj * n + ii;
                    if (pre.receiver[q] == c && (up < 0 || pre.discharge[q] > pre.discharge[up])) up = q;
                }
                c = up;
            }
            List<Integer> own = new ArrayList<>();                        // its land (the funnel's too), for a tide delta's channel net
            for (int k = 0; k < n * n; k++) if (f[k] != 0 || funnelGround.containsKey(k)) own.add(k);
            builtAt.add(new int[] {ai, aj});
            runs.add(new Run(a, u, v, dx, dz, len, g, hs, fingers, sc.kind() == DeltaScore.TIDE, own.stream().mapToInt(Integer::intValue).toArray()));
            out.add(new Built(originX + (u + 0.5) * cell, originZ + (v + 0.5) * cell, dx, dz, sc, fingers));
        }
        sealedSeas(n, h, cont, kind, zone, ys, openBefore);
        boolean[] carved = new boolean[n * n];                              // the ways cut so far (routeThrough)
        if (s.deltasV2) for (Run run : runs) {
            int[] way = outletWays.get(run.a());
            if (way != null) holdOutlet(n, h, kind, way, ys, carved);
            routeThrough(n, h, cont, kind, pre, run, ys, cell, s.deltasV2, carved);
        }
        return out;
    }

    /** What routeThrough needs of a delta built: its river's mouth node a, axis origin (u, v) and direction, length, funnel weight g, hash, and its courses (lanes replaced). */
    private record Run(int a, double u, double v, double dx, double dz, double len, double g, long hs, List<double[]> fingers,
                       boolean tide, int[] land) {}

    /** holdOutlet: a lake's way out is lowered only where its pass stands under this (base blocks; RegionGenerator.OUTLET_CUT, as far as the final routing cuts an outlet), from HOLD_OUTLET_TOP at the lake to HOLD_OUTLET_END at the outlet (over PATH_TOP, where routeThrough's way across the delta starts). */
    static final double HOLD_OUTLET_MAX = 10, HOLD_OUTLET_TOP = 0.7, HOLD_OUTLET_END = 0.4;

    /**
     * An enclosed sea's way out (lakeOutlets: way, the outlet first, up to the lake) whose water built a delta: lowered
     * to fall from HOLD_OUTLET_TOP at the lake to HOLD_OUTLET_END at the outlet, just over routeThrough's way across the delta, so the final
     * routing (RegionGenerator.enclosedSeasAsLand, which looks again on the finished ground) still finds it the lowest
     * way out. Raised beside the outlet, the delta's land made another low pass lower, and the lake's river reached the
     * sea elsewhere (the user, 2026-12-20, seed 1609499963358790291 at -2122 -14993 and -1535 -15149). Not through
     * hills (pass over HOLD_OUTLET_MAX).
     */
    private static void holdOutlet(int n, float[] h, byte[] kind, int[] way, double ys, boolean[] held) {
        float pass = 0;
        for (int c : way) pass = Math.max(pass, h[c]);
        if (pass > HOLD_OUTLET_MAX * ys) return;
        java.util.Set<Integer> on = new java.util.HashSet<>();
        for (int c : way) on.add(c);
        for (int q = 0; q < way.length; q++) {
            int c = way[q];
            double t = way.length > 1 ? (double) q / (way.length - 1) : 1;      // 0 at the outlet, 1 at the lake
            double top = (HOLD_OUTLET_END + (HOLD_OUTLET_TOP - HOLD_OUTLET_END) * t) * ys;
            if (h[c] > top) h[c] = (float) top;
            held[c] = true;
        }
        // Its banks: other land beside it (not the delta's: routeThrough carries it on across that) over it, so the river
        // does not leave it for the low land round the delta's head on the way.
        for (int c : way) {
            int ci = c % n, cj = c / n;
            float bank = (float) (h[c] + PATH_BANK * ys);
            for (int d = 0; d < 8; d++) {
                int ii = ci + DIR_X[d], jj = cj + DIR_Z[d];
                if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                int k = jj * n + ii;
                if (on.contains(k) || held[k] || kind[k] != 0 || h[k] < 0) continue;
                if (h[k] < bank) h[k] = bank;
            }
        }
    }

    /** A river's way across delta land costs this much more per node beside the open sea (routeThrough). */
    static final double PATH_SEA_SIDE = 2.0;
    /**
     * ... and this much more within PATH_LAND_R nodes of land that is no delta's: it crosses the delta, not along its
     * landward edge (the user, 2026-12-20, seed 1609499963358790291 at -1535 -15149: the river ran along the back of its
     * delta to the sea at one side; the user earlier, "a river that flows between the land and the delta").
     */
    static final double PATH_LAND_SIDE = 2.0;
    static final int PATH_LAND_R = 1;
    /** ... and each node of the delta's axis it gets along lowers its end's cost by this (it heads for the delta's front). */
    static final double PATH_ALONG = 1.5;
    /** Its cost per node rises by up to 2 x PATH_WANDER with a noise PATH_WANDER_SIZE nodes across, so it wanders. */
    static final double PATH_WANDER = 4.0, PATH_WANDER_SIZE = 6.0;
    /** ... and by PATH_APART within PATH_APART_R nodes of another delta's way. */
    static final double PATH_APART = 3.0;
    static final int PATH_APART_R = 2;
    /** Its bed: base blocks over the sea at the mouth end and at the sea (under LAND_EDGE, the lowest delta land). */
    static final double PATH_TOP = 0.3, PATH_END = 0.1;
    /** Land beside it is kept at least this much (base blocks) over it. */
    static final double PATH_BANK = 0.1;

    /**
     * The river's way across its delta, cut into the delta's land, and a tide
     * delta's braid laid along it. The delta's shape alone (a trough down its
     * axis) did not hold the routing: where old land stood in the axis's way,
     * or the delta's land left the sea beside the mouth, the river ran round the
     * delta's edge between it and the land (the user, 2026-12-19, seed
     * 7863235972123198193 at -129 -799: "a river that flows between the land and
     * the delta, instead of flowing directly through the delta"); and where
     * deltas grew together across a whole bay, the river crossed the plain on
     * whatever way the routing found, while its braid's lanes were laid round
     * the axis near its head: they started up to 7 nodes from the river and were
     * never made, and the plain was left to rain creeks joining the river (seed
     * 7863235972123198193 at 6979 11352: 15 lanes made of 170 proposed; "there
     * should be tons of splits").
     *
     * The way: from the mouth node over delta land (any delta's) to delta land
     * beside the open sea, the least cost (nodes, PATH_SEA_SIDE more beside the
     * sea) less PATH_ALONG x how far down the delta's axis it ends. Its nodes
     * fall from PATH_TOP to PATH_END, under every delta's land, and land beside
     * them stands PATH_BANK higher, so the routing carries the river down it.
     * A tide delta's braid (g > 0) is then laid along the way (braid, as funnel
     * lays it along its line): splitting from where the river enters its delta,
     * its levels spread down the way, and the lanes fan out over the delta's
     * land to the sea.
     */
    private static void routeThrough(int n, float[] h, float[] cont, byte[] kind, FlowField pre, Run run, double ys, double cell, boolean v2, boolean[] carved) {
        int nn = n * n;
        // The way starts where the river comes onto delta land: a tide delta's funnel made its last
        // reach above the mouth delta land too.
        int a = run.a();
        for (int step = 0; step < 4 * run.len(); step++) {
            int ci = a % n, cj = a / n, up = -1;
            for (int d = 0; d < 8; d++) {
                int ii = ci + DIR_X[d], jj = cj + DIR_Z[d];
                if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                int q = jj * n + ii;
                if (pre.receiver[q] == a && (up < 0 || pre.discharge[q] > pre.discharge[up])) up = q;
            }
            if (up < 0 || kind[up] == 0 || h[up] < 0) break;
            a = up;
        }
        boolean[] open = openSea(n, h, cont);
        double[] cost = new double[nn];
        int[] from = new int[nn];
        java.util.Arrays.fill(cost, Double.MAX_VALUE);
        java.util.PriorityQueue<double[]> pq = new java.util.PriorityQueue<>((p, q) -> Double.compare(p[0], q[0]));
        cost[a] = 0;
        from[a] = -1;
        pq.add(new double[] {0, a});
        int end = -1;
        double endVal = Double.MAX_VALUE;
        while (!pq.isEmpty()) {
            double[] e = pq.poll();
            int c = (int) e[1];
            if (e[0] > cost[c]) continue;
            int ci = c % n, cj = c / n;
            if (c != a && besideSea(n, open, h, c)) {
                double val = cost[c] - PATH_ALONG * (1 + PATH_WANDER) * ((ci - run.u()) * run.dx() + (cj - run.v()) * run.dz());
                if (val < endVal) { endVal = val; end = c; }
                continue;                                                    // the way ends at the sea
            }
            for (int d = 0; d < 8; d++) {
                int ii = ci + DIR_X[d], jj = cj + DIR_Z[d];
                if (ii < EDGE_KEEP || jj < EDGE_KEEP || ii >= n - EDGE_KEEP || jj >= n - EDGE_KEEP) continue;
                int q = jj * n + ii;
                if (kind[q] == 0 || h[q] < 0) continue;                      // only over delta land
                // Dearer where a noise runs high, so the way wanders as a river would (the least cost
                // over even ground ran in straight lines, a canal across the plain).
                double wander = 1 + PATH_WANDER * (1 + Noise.fbm(run.hs() ^ 0x57414E44L, ii / PATH_WANDER_SIZE, jj / PATH_WANDER_SIZE, 2));
                // Apart from the ways cut before (deltas grown together across a bay: all their rivers
                // met on the plain in one place, joining instead of splitting).
                boolean near = false;
                for (int dj = -PATH_APART_R; dj <= PATH_APART_R && !near; dj++)
                    for (int di = -PATH_APART_R; di <= PATH_APART_R && !near; di++) near = carved[(jj + dj) * n + ii + di];
                double step = (d % 2 == 0 ? 1 : Math.sqrt(2)) * wander * (besideSea(n, open, h, q) ? 1 + PATH_SEA_SIDE : 1) * (near ? 1 + PATH_APART : 1)
                    * (besideLand(n, kind, h, q) ? 1 + PATH_LAND_SIDE : 1);
                if (cost[c] + step < cost[q]) {
                    cost[q] = cost[c] + step;
                    from[q] = c;
                    pq.add(new double[] {cost[q], q});
                }
            }
        }
        if (end < 0) return;
        List<Integer> way = new ArrayList<>();                               // from the sea end up to the mouth
        for (int c = end; c >= 0; c = from[c]) way.add(c);
        double[] s = new double[way.size()];                                 // nodes from the sea end
        for (int q = 1; q < way.size(); q++) {
            int p0 = way.get(q - 1), p1 = way.get(q);
            s[q] = s[q - 1] + Math.hypot(p1 % n - p0 % n, p1 / n - p0 / n);
        }
        double S = Math.max(1e-6, s[s.length - 1]);
        for (int q = 0; q + 1 < way.size(); q++) {                           // not the mouth node: the river's own land
            int k = way.get(q);
            double bed = (PATH_END + (PATH_TOP - PATH_END) * s[q] / S) * ys;
            h[k] = (float) Math.min(h[k], bed);
            carved[k] = true;                                                // (banks of later ways leave it: a bump dammed it into a lake)
            int ki = k % n, kj = k / n;
            for (int d = 0; d < 8; d++) {
                int q2 = (kj + DIR_Z[d]) * n + ki + DIR_X[d];
                if (h[q2] >= 0 && !carved[q2] && !way.contains(q2) && h[q2] < bed + PATH_BANK * ys) h[q2] = (float) (bed + PATH_BANK * ys);
            }
        }
        if (run.g() <= 0) return;
        // ---- a tide-dominated delta: its whole land for a channel net (RiverNetwork.computeTideNet), no braid
        if (run.tide()) {
            run.fingers().removeIf(c -> c.length > 5 && (c[5] == 2 || c[5] == 3));
            double[] net = new double[7 + 2 * run.land().length];
            net[0] = (a % n + 0.5) * cell;
            net[1] = (a / n + 0.5) * cell;
            net[2] = 1;
            net[3] = -1;
            net[5] = 3;
            for (int q = 0; q < run.land().length; q++) {
                net[7 + 2 * q] = (run.land()[q] % n + 0.5) * cell;
                net[8 + 2 * q] = (run.land()[q] / n + 0.5) * cell;
            }
            run.fingers().add(net);
            return;
        }
        // ---- the braid along the way
        // The line, from the seaward end up (node coords, s): the way smoothed
        // (its 8-way steps would zigzag the lanes), carried on out to sea in
        // its last direction, and up the river past the mouth.
        List<double[]> line = new ArrayList<>();
        int m = way.size();
        double[][] pt = new double[m][];
        for (int q = 0; q < m; q++) {
            double sx = 0, sz = 0;
            int cnt = 0;
            for (int r = Math.max(0, q - 2); r <= Math.min(m - 1, q + 2); r++) { sx += way.get(r) % n; sz += way.get(r) / n; cnt++; }
            pt[q] = q == 0 || q == m - 1 ? new double[] {way.get(q) % n, way.get(q) / n} : new double[] {sx / cnt, sz / cnt};
        }
        int back = Math.min(m - 1, 3);
        double ex = pt[0][0] - pt[back][0], ez = pt[0][1] - pt[back][1], el = Math.hypot(ex, ez);
        if (el < 1e-6) { ex = run.dx(); ez = run.dz(); } else { ex /= el; ez /= el; }
        double seaRun = FUNNEL_SEA * run.len();
        line.add(new double[] {pt[0][0] + ex * seaRun, pt[0][1] + ez * seaRun, -seaRun});
        for (int q = 0; q < m; q++) line.add(new double[] {pt[q][0], pt[q][1], s[q]});
        {
            int c = a;
            double sl = S, lx = a % n, lz = a / n;
            for (int step = 0; step < 2 * run.len(); step++) {
                int ci = c % n, cj = c / n, up = -1;
                for (int d = 0; d < 8; d++) {
                    int ii = ci + DIR_X[d], jj = cj + DIR_Z[d];
                    if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                    int q = jj * n + ii;
                    if (pre.receiver[q] == c && (up < 0 || pre.discharge[q] > pre.discharge[up])) up = q;
                }
                if (up < 0) break;
                c = up;
                sl += Math.hypot(c % n - lx, c / n - lz);
                lx = c % n;
                lz = c / n;
                line.add(new double[] {lx, lz, sl});
            }
        }
        // The funnel: wc wide at the sea (as funnel's), narrowing exponentially to BRAID_HEAD_W where
        // the river comes onto the delta, so the braid splits from there; cut to the room for lanes,
        // how far delta land, low land and sea (past the end, only sea) reach either side. (Kept wc
        // wide the whole way, lanes jumped out across the plain and crowded: half as many were made.)
        double wc = run.g() * Math.max(FUNNEL_COAST * run.len(), FUNNEL_MIN);
        if (wc <= BRAID_HEAD_W) return;
        double decay = S / Math.log(Math.max(1.5, wc / BRAID_HEAD_W));
        Room room = new Room(wc, decay, -seaRun, line.get(line.size() - 1)[2]);
        double x0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, z0 = Double.MAX_VALUE, z1 = -Double.MAX_VALUE;
        for (double[] p : line) { x0 = Math.min(x0, p[0]); x1 = Math.max(x1, p[0]); z0 = Math.min(z0, p[1]); z1 = Math.max(z1, p[1]); }
        double pad = funnelHalf(-seaRun, wc, decay) + 2;
        for (int j = Math.max(0, (int) Math.floor(z0 - pad)); j <= Math.min(n - 1, (int) Math.ceil(z1 + pad)); j++) {
            for (int i = Math.max(0, (int) Math.floor(x0 - pad)); i <= Math.min(n - 1, (int) Math.ceil(x1 + pad)); i++) {
                int k = j * n + i;
                double[] sd = lineFrame(line, i, j);
                if (sd[2] >= funnelHalf(sd[0], wc, decay)) continue;
                // Delta land, low land and sea (as funnel's room); past the end only sea: lanes ending on
                // land found none.
                if (sd[0] >= 0 ? kind[k] != 0 || h[k] <= FUNNEL_MAX_H * ys : h[k] < 0) room.add(sd[0], sd[1]);
            }
        }
        room.smooth();
        List<double[]> lanes = new ArrayList<>();
        braid(line, room, run.len(), run.hs(), S, 0, lanes, v2);
        run.fingers().removeIf(c -> c.length > 5 && c[5] == 2);
        for (double[] ln : lanes) {                                          // node coords -> blocks from the grid origin
            ln[0] = (ln[0] + 0.5) * cell;
            ln[1] = (ln[1] + 0.5) * cell;
            for (int q = 7; q < ln.length; q++) ln[q] = (ln[q] + 0.5) * cell;
        }
        run.fingers().addAll(lanes);
    }

    /** True if node k has open sea (open, under the sea's level) among its 8 neighbours. */
    /** Is node k beside land that is no delta's (kind 0, over the sea)? Within PATH_LAND_R nodes. */
    private static boolean besideLand(int n, byte[] kind, float[] h, int k) {
        int ki = k % n, kj = k / n;
        for (int dj = -PATH_LAND_R; dj <= PATH_LAND_R; dj++) for (int di = -PATH_LAND_R; di <= PATH_LAND_R; di++) {
            int ii = ki + di, jj = kj + dj;
            if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
            int q = jj * n + ii;
            if (kind[q] == 0 && h[q] >= 0) return true;
        }
        return false;
    }

    private static boolean besideSea(int n, boolean[] open, float[] h, int k) {
        int ki = k % n, kj = k / n;
        for (int d = 0; d < 8; d++) {
            int ii = ki + DIR_X[d], jj = kj + DIR_Z[d];
            if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
            int q = jj * n + ii;
            if (open[q] && h[q] < 0) return true;
        }
        return false;
    }

    /**
     * Sea nodes (under sea level, 4-connected) joined to the open sea: to the
     * region's edge, or in a sea too large to be enclosed (see below). A sea reaching the edge may go on to the ocean in the neighbour,
     * which this region cannot see: counted open. (Only the deep band counted
     * until 2026-12-04, and a bay whose way out lay in the next region was
     * taken for sealed and filled with delta land up to the border, the user,
     * seed 1570472802633882531 at -1674 4447: "deltas are still getting cut at
     * region borders".)
     */
    /**
     * Enclosed seas' lakes (PlateWorld pockets: continentalness POCKET_CONT, under the sea's level) drain to
     * the sea through the lowest pass on their rim (as RegionGenerator.enclosedSeasAsLand cuts their outlet).
     * The last land node on that way gets, in dis, all that runs into the lake besides its own, and in recv
     * the open sea node it runs into.
     */
    private static final int[] DIR_X = {1, 1, 0, -1, -1, -1, 0, 1}, DIR_Z = {0, 1, 1, 1, 0, -1, -1, -1};

    private static void lakeOutlets(int n, float[] h, float[] cont, FlowField pre, boolean[] open, double[] dis, int[] recv,
                                    java.util.Map<Integer, int[]> ways) {
        int nn = n * n;
        boolean[] pocket = new boolean[nn], seen = new boolean[nn];
        // Any closed sea too (not open: the network routes it as land, RegionGenerator.enclosedSeasAsLand,
        // and its river runs on through it): a big river crossing a long inland sea too deep for a pocket
        // reached the coast with no delta (the user, 2026-12-19, seed 8103489520678598955 at -10407 -14890).
        for (int k = 0; k < nn; k++) pocket[k] = h[k] < 0 && (cont[k] == (float) PlateWorld.POCKET_CONT || !open[k]);
        int[] queue = new int[nn], stamp = new int[nn], parent = new int[nn];
        float[] best = new float[nn];
        int round = 0;
        for (int k0 = 0; k0 < nn; k0++) {
            if (!pocket[k0] || seen[k0]) continue;
            int head = 0, tail = 0;
            queue[tail++] = k0;
            seen[k0] = true;
            while (head < tail) {
                int c = queue[head++], ci = c % n, cj = c / n;
                for (int d = 0; d < 8; d++) {
                    int ii = ci + DIR_X[d], jj = cj + DIR_Z[d];
                    if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                    int q = jj * n + ii;
                    if (seen[q] || !pocket[q]) continue;
                    seen[q] = true;
                    queue[tail++] = q;
                }
            }
            round++;
            // What runs in: every land node whose water goes into this lake.
            for (int q = 0; q < tail; q++) stamp[queue[q]] = -round;
            double in = 0;
            for (int k = 0; k < nn; k++) {
                int r = pre.receiver[k];
                if (r >= 0 && h[k] >= 0 && stamp[r] == -round) in += pre.discharge[k];
            }
            // The lowest way out (its highest point as low as can be) to open sea that is no lake.
            java.util.PriorityQueue<long[]> pq = new java.util.PriorityQueue<>((x, y) -> Float.compare(Float.intBitsToFloat((int) x[0]), Float.intBitsToFloat((int) y[0])));
            for (int q = 0; q < tail; q++) {
                int c = queue[q];
                stamp[c] = round; best[c] = h[c]; parent[c] = -1;
                pq.add(new long[] {Float.floatToIntBits(h[c]), c});
            }
            int sea = -1;
            while (!pq.isEmpty()) {
                long[] e = pq.poll();
                int c = (int) e[1];
                float p = Float.intBitsToFloat((int) e[0]);
                if (p > best[c]) continue;
                if (h[c] < 0 && !pocket[c] && open[c]) { sea = c; break; }
                int ci = c % n, cj = c / n;
                for (int d = 0; d < 8; d++) {
                    int ii = ci + DIR_X[d], jj = cj + DIR_Z[d];
                    if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                    int q = jj * n + ii;
                    float np = Math.max(p, h[q]);
                    if (stamp[q] == round && best[q] <= np) continue;
                    stamp[q] = round; best[q] = np; parent[q] = c;
                    pq.add(new long[] {Float.floatToIntBits(np), q});
                }
            }
            if (sea < 0) continue;
            int a = parent[sea];
            if (a < 0 || pocket[a] || h[a] < 0) continue;                        // the lake opens on the sea itself
            dis[a] += in;
            recv[a] = sea;
            if (ways != null) {
                List<Integer> way = new ArrayList<>();                            // the outlet first, up to the lake
                for (int c = a; c >= 0 && !pocket[c] && way.size() < 160; c = parent[c]) way.add(c);
                ways.put(a, way.stream().mapToInt(Integer::intValue).toArray());
            }
        }
    }

    /** The open sea node nearest node a within MOUTH_REACH nodes (build), or -1. */
    private static int openNear(int n, boolean[] open, int a) {
        int ai = a % n, aj = a / n, best = -1;
        double bd = Double.MAX_VALUE;
        for (int j = Math.max(0, aj - MOUTH_REACH); j <= Math.min(n - 1, aj + MOUTH_REACH); j++)
            for (int i = Math.max(0, ai - MOUTH_REACH); i <= Math.min(n - 1, ai + MOUTH_REACH); i++) {
                double d = Math.hypot(i - ai, j - aj);
                if (d <= MOUTH_REACH && d < bd && open[j * n + i]) { bd = d; best = j * n + i; }
            }
        return best;
    }

    /** How far (nodes) a river's mouth into a closed pit of sea looks for the open sea (build, openNear). */
    static final int MOUTH_REACH = 3;

    private static boolean[] openSea(int n, float[] h, float[] cont) {
        boolean[] open = new boolean[n * n];
        java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
        for (int k = 0; k < n * n; k++) {
            if (h[k] >= 0) continue;
            int i = k % n, j = k / n;
            if (i == 0 || j == 0 || i == n - 1 || j == n - 1) { open[k] = true; queue.add(k); }
        }
        floodSea(n, h, open, queue, null);
        // A sea that does not reach the edge is open only if it is too large to be an enclosed
        // sea (RegionGenerator.ENCLOSED_CAP): the network routes smaller ones as land and the
        // rivers run on through them (enclosedSeasAsLand). Its deep middle (continentalness
        // -0.5 and under) counted as open too until 2026-12-19, so a big river crossing a long
        // inland sea ended in it here, and reached the coast with no delta (the user, seed
        // 8103489520678598955 at -10407 -14890).
        boolean[] seen = open.clone();
        java.util.List<Integer> patch = new ArrayList<>();
        for (int k = 0; k < n * n; k++) {
            if (h[k] >= 0 || seen[k]) continue;
            patch.clear();
            seen[k] = true;
            queue.add(k);
            floodSea(n, h, seen, queue, patch);
            if (patch.size() > RegionGenerator.ENCLOSED_CAP) for (int q : patch) open[q] = true;
        }
        return open;
    }

    /** Floods mark from the queued sea nodes through 4-connected sea (h < 0), adding each node reached (the queued ones too) to patch, if any. */
    private static void floodSea(int n, float[] h, boolean[] mark, java.util.ArrayDeque<Integer> queue, java.util.List<Integer> patch) {
        while (!queue.isEmpty()) {
            int k = queue.poll(), i = k % n, j = k / n;
            if (patch != null) patch.add(k);
            for (int d = 0; d < 4; d++) {
                int ii = i + (d == 0 ? 1 : d == 1 ? -1 : 0), jj = j + (d == 2 ? 1 : d == 3 ? -1 : 0);
                if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                int q = jj * n + ii;
                if (mark[q] || h[q] >= 0) continue;
                mark[q] = true;
                queue.add(q);
            }
        }
    }

    /**
     * Sea cut off from the open ocean by delta land becomes delta land: every
     * part of the sea (nodes under it, 4-connected) that was open sea before the
     * deltas (openBefore) and is not now (openSea), where it touches a delta's land, takes the kind of
     * that delta and LAND_EDGE. A delta grown across the bay its river flowed
     * into left the bay a closed pocket of sea, and the river ended there
     * without ever reaching the ocean (the user, seed 4 at 1021 2161). The
     * per-delta check (build) only looked inside the delta's box, and this
     * pocket reached past it. A pocket with a short way out across delta land
     * gets a channel cut there instead (outlet) and stays water.
     */
    private static void sealedSeas(int n, float[] h, float[] cont, byte[] kind, byte[] zone, double ys, boolean[] openBefore) {
        boolean[] open = openSea(n, h, cont);
        java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
        boolean[] seen = new boolean[n * n];
        for (int k0 = 0; k0 < n * n; k0++) {
            // Only sea the deltas closed off: a pocket closed before them stays as it was.
            if (open[k0] || seen[k0] || h[k0] >= 0 || !openBefore[k0]) continue;
            // One closed pocket: does it touch delta land?
            java.util.ArrayList<Integer> pocket = new java.util.ArrayList<>();
            seen[k0] = true;
            queue.add(k0);
            byte touch = 0;
            while (!queue.isEmpty()) {
                int k = queue.poll(), i = k % n, j = k / n;
                pocket.add(k);
                for (int d = 0; d < 4; d++) {
                    int ii = i + (d == 0 ? 1 : d == 1 ? -1 : 0), jj = j + (d == 2 ? 1 : d == 3 ? -1 : 0);
                    if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                    int q = jj * n + ii;
                    if (h[q] >= 0) { if (kind[q] != 0) touch = kind[q]; continue; }
                    if (seen[q]) continue;
                    seen[q] = true;
                    queue.add(q);
                }
            }
            if (touch == 0) continue;
            // First a channel out: the shortest way across delta land (at most
            // OUTLET_MAX nodes) to open sea is cut down to the sea floor, so the
            // pocket stays water. Filling every pocket filled the water between
            // a tidal funnel's bars and mudflats, and whole bays with it (seed 0
            // at 1300 -1780: 27 pockets, up to 66 nodes).
            List<Integer> out = outlet(n, h, kind, open, pocket);
            if (out != null) {
                for (int q : out) {
                    h[q] = (float) (-OUTLET_DEPTH * ys);
                    kind[q] = 0;
                    open[q] = true;
                }
                for (int k : pocket) open[k] = true;
                continue;
            }
            for (int k : pocket) {
                h[k] = (float) (LAND_EDGE * ys);
                cont[k] = Math.max(cont[k], 0.02f);
                kind[k] = touch;
                zone[k] = touch;
            }
        }
    }

    /** A sealed pocket's channel out crosses at most this many nodes of delta land (sealedSeas). */
    static final int OUTLET_MAX = 6;
    /** ... cut this deep (base blocks under the sea). */
    static final double OUTLET_DEPTH = 1.5;

    /**
     * The delta land nodes (kind != 0, over the sea) of the shortest 4-connected
     * way from `pocket` to open sea, at most OUTLET_MAX of them; null if none.
     */
    private static List<Integer> outlet(int n, float[] h, byte[] kind, boolean[] open, List<Integer> pocket) {
        java.util.HashMap<Integer, Integer> from = new java.util.HashMap<>();
        java.util.HashMap<Integer, Integer> depth = new java.util.HashMap<>();
        java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
        for (int k : pocket) { from.put(k, -1); depth.put(k, 0); queue.add(k); }
        while (!queue.isEmpty()) {
            int k = queue.poll(), i = k % n, j = k / n, dk = depth.get(k);
            for (int d = 0; d < 4; d++) {
                int ii = i + (d == 0 ? 1 : d == 1 ? -1 : 0), jj = j + (d == 2 ? 1 : d == 3 ? -1 : 0);
                if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                int q = jj * n + ii;
                if (from.containsKey(q)) continue;
                if (open[q] && dk > 0) {                                    // reached open sea: the land nodes back to the pocket
                    List<Integer> path = new ArrayList<>();
                    for (int c = k; depth.get(c) > 0; c = from.get(c)) path.add(c);
                    return path;
                }
                if (h[q] < 0 || kind[q] == 0 || dk >= OUTLET_MAX) continue;  // only across delta land
                from.put(q, k);
                depth.put(q, dk + 1);
                queue.add(q);
            }
        }
        return null;
    }

    /**
     * Tide-dominated funnels (funnel): from tide share FUNNEL_SHARE_0 (none)
     * to _1 (in full). Half width at the coast FUNNEL_COAST x the delta's
     * length (at least FUNNEL_MIN nodes), narrowing exponentially upstream to
     * FUNNEL_HEAD nodes FUNNEL_UP x the length up (funnelDecay); seaward it
     * widens on, half as fast, out to FUNNEL_SEA x the length (the line's
     * seaward end). Low land in it up from the coast (up to FUNNEL_MAX_H base
     * blocks) becomes low delta land, which the braided channels (braid) cut
     * through.
     */
    static final double FUNNEL_SHARE_0 = 0.3, FUNNEL_SHARE_1 = 0.6, FUNNEL_COAST = 0.8, FUNNEL_HEAD = 0.6,
        FUNNEL_UP = 1.5, FUNNEL_SEA = 0.6, FUNNEL_MAX_H = 4.0, FUNNEL_MIN = 4.5;
    /**
     * The braid (see braid): it starts where the funnel is BRAID_HEAD_W nodes
     * wide either side; split levels BRAID_STEP_0 .. _1 nodes apart, at most
     * BRAID_LEVELS; the lanes spread over BRAID_SPREAD of the funnel's half
     * width, a new lane moving out to its place over BRAID_TURN of a level;
     * a level only where every lane then has BRAID_ROOM nodes of the funnel's
     * width (channel and island); BRAID_WOBBLE nodes of sideways wander
     * (wavelength BRAID_WAVE nodes); the lanes run BRAID_OUT nodes past the
     * coast (RiverNetwork carries each on to open sea).
     */
    static final double BRAID_HEAD_W = 0.7, BRAID_STEP_0 = 0.9, BRAID_STEP_1 = 1.5, BRAID_SPREAD = 0.85, BRAID_TURN = 0.7,
        BRAID_ROOM = 1.0, BRAID_WOBBLE = 0.2, BRAID_WAVE = 3.0, BRAID_OUT = 1.0;
    static final int BRAID_LEVELS = 5;

    /**
     * A tide-dominated delta's funnel of braided channels (the user: "lets
     * instead crazily split the river and join it back, i want splits quickly
     * splitting again prior to even joining back, and maybe not ever joining
     * back until they reach the ocean, as they split they will leave a funnel
     * shape from expanding outward and leave islands in their middle"). The
     * river's last reach (its donors up from the mouth node a, by the
     * preliminary routing) and the delta's axis on out to sea make one line;
     * round it the funnel's half width grows exponentially seaward (by the
     * tide's weight g). The whole funnel becomes low delta land (heights into
     * `ground`, set after build's own: falling from LAND_TOP at its head to
     * LAND_EDGE at its seaward end, with a TROUGH along the line, so the
     * routing carries the river down the middle); the braid's lanes (into
     * `lanes`) cut it into islands. Before (rounds 47-49): the funnel was cut
     * into sea, with sandbars and mudflats put back in it; they never read as
     * a river's islands.
     */
    private static void funnel(int n, float[] h, float[] cont, float[] f, FlowField pre, int a, double u, double v, double dx, double dz,
                               double len, double g, long hs, double ys, java.util.Map<Integer, Float> ground, List<double[]> lanes,
                               boolean v2) {
        // The line, from the seaward end up: points (node coords) and s (nodes, + upstream, - seaward).
        List<double[]> line = new ArrayList<>();
        line.add(new double[] {u + dx * FUNNEL_SEA * len, v + dz * FUNNEL_SEA * len, -FUNNEL_SEA * len});
        line.add(new double[] {u, v, 0});
        double s = 0;
        int c = a;
        double px = u, pz = v;
        while (c >= 0 && s < FUNNEL_UP * len) {
            int ci = c % n, cj = c / n;
            s += Math.hypot(ci - px, cj - pz);
            line.add(new double[] {ci, cj, s});
            px = ci;
            pz = cj;
            int up = -1;                                                  // the donor carrying the most water
            for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                int ii = ci + di, jj = cj + dj;
                if ((di == 0 && dj == 0) || ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                int q = jj * n + ii;
                if (pre.receiver[q] == c && (up < 0 || pre.discharge[q] > pre.discharge[up])) up = q;
            }
            c = up;
        }
        double wc = g * Math.max(FUNNEL_COAST * len, FUNNEL_MIN), decay = funnelDecay(wc, len);
        double sTop = line.get(line.size() - 1)[2], sSea = -FUNNEL_SEA * len;
        // The braid starts no higher up than the river's line stays low (each
        // line node up from the coast under FUNNEL_MAX_H, so the funnel
        // flattens it to delta land and the river runs at the sea's level):
        // from where the funnel narrows to BRAID_HEAD_W, a big river's head lay
        // 15 nodes up, still above the sea, and no lane could leave it (seed 7
        // at -1840 1992).
        double sLow = 0;
        for (int p = 2; p < line.size(); p++) {
            double[] lp = line.get(p);
            int k = (int) lp[1] * n + (int) lp[0];
            if (h[k] > FUNNEL_MAX_H * ys) break;
            sLow = lp[2];
        }
        // Too little low land up from the coast (a steep valley): the funnel
        // is built out into the sea instead, from the coast to its seaward
        // end, as tide deltas build islands out in front of their mouths.
        boolean seaward = sLow < BRAID_MIN_LAND;
        double x0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, z0 = Double.MAX_VALUE, z1 = -Double.MAX_VALUE;
        for (double[] p : line) { x0 = Math.min(x0, p[0]); x1 = Math.max(x1, p[0]); z0 = Math.min(z0, p[1]); z1 = Math.max(z1, p[1]); }
        double pad = funnelHalf(sSea, wc, decay) + 2;
        Room room = new Room(wc, decay, sSea, sTop);
        for (int j = Math.max(EDGE_KEEP, (int) Math.floor(z0 - pad)); j <= Math.min(n - 1 - EDGE_KEEP, (int) Math.ceil(z1 + pad)); j++) {
            for (int i = Math.max(EDGE_KEEP, (int) Math.floor(x0 - pad)); i <= Math.min(n - 1 - EDGE_KEEP, (int) Math.ceil(x1 + pad)); i++) {
                int k = j * n + i;
                if (cont[k] <= -0.5f) continue;
                double[] sd = lineFrame(line, i, j);
                double w = funnelHalf(sd[0], wc, decay);
                if (sd[2] >= w) continue;
                boolean ocean = pre.isOcean(k);
                if (ocean || h[k] <= FUNNEL_MAX_H * ys) room.add(sd[0], sd[1]);      // room for lanes: low land or sea
                // Only land, up from the coast: the sea in front stays sea (made
                // land at first, the funnel filled whole bays, the lanes ending
                // in its plain, seed 0 at 1440 -1720).
                if (seaward ? sd[0] > 0.5 || sd[0] < sSea : pre.isOcean(k) || sd[0] < 0) continue;
                if (!pre.isOcean(k) && h[k] > FUNNEL_MAX_H * ys) continue;      // hills stay: the funnel narrows there
                double t = Noise.clamp(sd[0] / Math.max(1e-6, sTop), 0, 1);
                double gr = LAND_EDGE + (LAND_TOP - LAND_EDGE) * t + TROUGH * (1.0 - Math.exp(-sd[1] * sd[1] / 2.0));
                f[k] = Math.max(f[k], 0.5f);
                ground.put(k, (float) (gr * ys));
            }
        }
        // The lanes run to the line's seaward end either way: across the
        // delta's own flats in front of the old mouth (they reached 5 nodes
        // out, and lanes ending a node past the mouth never found the sea:
        // all 7 of seed 0's 65-creek braid at 720 2240 were dropped).
        room.smooth();
        braid(line, room, len, hs, seaward ? 0.5 : sLow, sSea, lanes, v2);
    }

    /**
     * The room a braid's lanes have either side of the funnel's line, along
     * it: the funnel's half width (wc, decay), cut to how far low land (or
     * sea) actually reaches on that side (nodes of hills beside a big river's
     * estuary put its outer lanes on the slopes, and none of them found the
     * sea: seed 7 at -1840 1992). Kept in ROOM_BIN-node bins of s from the
     * line's seaward end, smoothed over ROOM_SMOOTH bins either way.
     */
    static final class Room {
        static final double ROOM_BIN = 0.5;
        static final int ROOM_SMOOTH = 5;   // (2 at first: lanes zigzagged with the room)
        final double wc, decay, s0;
        final double[] left, right;

        Room(double wc, double decay, double s0, double s1) {
            this.wc = wc;
            this.decay = decay;
            this.s0 = s0;
            int nb = (int) Math.ceil((s1 - s0) / ROOM_BIN) + 2;
            left = new double[nb];
            right = new double[nb];
        }

        /** A usable node at s, d to the line's side (+ right, - left): its far edge counts. */
        void add(double s, double d) {
            int b = bin(s);
            if (b < 0) return;
            if (d >= 0) right[b] = Math.max(right[b], d + 0.5);
            else left[b] = Math.max(left[b], -d + 0.5);
        }

        void smooth() {
            smooth(left);
            smooth(right);
        }

        private static void smooth(double[] a) {
            double[] c = a.clone();
            for (int i = 0; i < a.length; i++) {
                double sum = 0;
                int cnt = 0;
                for (int j = i - ROOM_SMOOTH; j <= i + ROOM_SMOOTH; j++) if (j >= 0 && j < c.length) { sum += c[j]; cnt++; }
                a[i] = sum / cnt;
            }
        }

        private int bin(double s) {
            int b = (int) Math.floor((s - s0) / ROOM_BIN);
            return b < 0 ? -1 : Math.min(b, left.length - 1);
        }

        /** Half width (nodes) for lanes at s on `side` (+1 right, -1 left). */
        double half(double s, int side) {
            double w = funnelHalf(s, wc, decay);
            int b = bin(s);
            if (b < 0) b = 0;                                            // past the seaward end: as at it
            return Math.min(w, side > 0 ? right[b] : left[b]);
        }
    }

    /**
     * Delta land not joined to the land (8-connected through delta land to a
     * node that was land before) is dropped: a tide delta's islands (tidal)
     * stood out at sea across a strip of water from the coast and its
     * funnel, and the delta read as two pieces (the user, seed
     * -1526188304311273387 at -472 -1135: "weirdly split into 2"). Rejected:
     * filling the strip, which buries the braid's lanes under a solid plain.
     * New worlds only (WorldSettings.deltasV2).
     */
    private static void dropDetached(int n, float[] f, FlowField pre, java.util.Map<Integer, Float> funnelGround) {
        boolean[] seen = new boolean[n * n];
        java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
        List<Integer> comp = new ArrayList<>();
        for (int k0 = 0; k0 < n * n; k0++) {
            if (f[k0] == 0 || seen[k0]) continue;
            comp.clear();
            boolean joined = false;
            seen[k0] = true;
            queue.add(k0);
            while (!queue.isEmpty()) {
                int k = queue.poll(), i = k % n, j = k / n;
                comp.add(k);
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                    int ii = i + di, jj = j + dj;
                    if ((di == 0 && dj == 0) || ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                    int q = jj * n + ii;
                    if (!pre.isOcean(q)) joined = true;
                    if (f[q] != 0 && !seen[q]) { seen[q] = true; queue.add(q); }
                }
            }
            if (joined) continue;
            for (int k : comp) { f[k] = 0; funnelGround.remove(k); }
        }
    }

    /** Low land (nodes along the line up from the coast) a funnel needs to braid inland; with less it is built out into the sea. */
    static final double BRAID_MIN_LAND = 3.0;

    /** (s, signed side offset, distance) of node position (x, z) from the funnel's line (nearest point). */
    private static double[] lineFrame(List<double[]> line, double x, double z) {
        double best = Double.MAX_VALUE, bs = 0, bd = 0;
        for (int p = 0; p + 1 < line.size(); p++) {
            double[] p0 = line.get(p), p1 = line.get(p + 1);
            double ex = p1[0] - p0[0], ez = p1[1] - p0[1], l2 = ex * ex + ez * ez;
            double t = l2 > 0 ? Noise.clamp(((x - p0[0]) * ex + (z - p0[1]) * ez) / l2, 0, 1) : 0;
            double qx = x - p0[0] - ex * t, qz = z - p0[1] - ez * t, d = Math.hypot(qx, qz);
            if (d < best) {
                best = d;
                bs = p0[2] + (p1[2] - p0[2]) * t;
                bd = (ex * qz - ez * qx) / Math.sqrt(Math.max(l2, 1e-9));   // signed: + on one side
            }
        }
        return new double[] {bs, bd, best};
    }

    /** Node position at s along the funnel's line, d to its side (+ as lineFrame); past its seaward end straight on. */
    private static double[] linePoint(List<double[]> line, double s, double d) {
        int p = 0;
        while (p + 2 < line.size() && line.get(p + 1)[2] < s) p++;
        double[] p0 = line.get(p), p1 = line.get(p + 1);
        double ex = p1[0] - p0[0], ez = p1[1] - p0[1], l = Math.max(1e-9, Math.hypot(ex, ez));
        double t = (s - p0[2]) / Math.max(1e-9, p1[2] - p0[2]);
        t = p == 0 ? Math.min(t, 1) : Noise.clamp(t, 0, 1);                // only the first segment extends seaward
        double tx = ex / l, tz = ez / l;
        return new double[] {p0[0] + ex * t - tz * d, p0[1] + ez * t + tx * d};
    }

    /**
     * The braid's lanes into `lanes`: from the funnel's head (where it is
     * BRAID_HEAD_W wide) down to BRAID_OUT past its seaward end sSea, split in
     * levels BRAID_STEP apart. The river itself (the trunk) runs down the
     * line's middle; at each level it splits in three (itself and a lane
     * either side, a third of its water each) and every other lane in two
     * (half each), each new lane taking the middle of its half of the old
     * one's part of the funnel's width; no lane ever joins another. Lanes sit
     * at fractions of BRAID_SPREAD x the funnel's half width, so as the
     * funnel widens seaward they spread with it: the funnel's shape, islands
     * between. A level is made only while every lane gets BRAID_ROOM of
     * width. Each lane is one stretch, from the level where it splits off to
     * the next level (where it splits in turn) or to the sea:
     * {head x, head z, water share, parent id (-1: the trunk), split s,
     * 2 (a braid), id, x0, z0, x1, z1, ...} in node coordinates (build turns
     * them into blocks), parents before children.
     */
    private static void braid(List<double[]> line, Room rm, double len, long hs, double sLow, double sLand,
                              List<double[]> lanes, boolean v2) {
        if (rm.wc <= BRAID_HEAD_W) return;
        double sHead = Math.min(sLow, rm.decay * Math.log(rm.wc / BRAID_HEAD_W)), sEnd = sLand - BRAID_OUT;
        double[] head = linePoint(line, sHead, 0);
        // Lanes alive: {id (-1: the trunk), lo, hi, share}. Stretches: id ->
        // {parent, share, s0, d0, frac, phase, end s, turn length}.
        List<double[]> alive = new ArrayList<>();
        alive.add(new double[] {-1, -1, 1, 1});
        java.util.Map<Integer, double[]> stretch = new java.util.LinkedHashMap<>();
        int next = 0;
        double sk = sHead;
        // The river (trunk) splits once, at the first level, and then runs on
        // to the sea with its third of the water; only the lanes split
        // further. (It split at every level before, thinning to 1/9 and
        // running past split after split: the user, seed
        // -1526188304311273387 at -472 -1135, "make the incoming river stop
        // at the first split it finds and increase its size".)
        boolean trunkSplit = false;
        // Levels down the funnel; one where the lanes would lack room is
        // skipped (near the head it is narrow: stopping there, nothing split).
        for (int level = 0, made = 0; made < BRAID_LEVELS; level++) {
            double step = BRAID_STEP_0 + (BRAID_STEP_1 - BRAID_STEP_0) * Hash.unit(Hash.of(hs, 600 + level));
            if (level > 0) sk -= made == 0 ? 0.5 * step : step;
            if (sk - 0.5 * step < sEnd) break;
            int count = 0;
            for (double[] l : alive) count += l[0] < 0 ? (trunkSplit ? 1 : 3) : 2;
            double room = BRAID_SPREAD * (rm.half(sk - BRAID_TURN * step, 1) + rm.half(sk - BRAID_TURN * step, -1)) / count;
            // Not wide enough yet for this many lanes: on down, where the
            // funnel is wider. (Stopping there left every braid at its first
            // split, 2 lanes: the next level, 7 lanes, never fitted at once.)
            if (room < BRAID_ROOM) continue;
            made++;
            List<double[]> born = new ArrayList<>();
            boolean trunkSplitsNow = v2 && !trunkSplit;                       // old worlds: the trunk splits at every level
            for (double[] l : alive) {
                double lo = l[1], hi = l[2], share = l[3];
                boolean trunk = l[0] < 0;
                if (trunk && trunkSplit) { born.add(l); continue; }             // split once already: on unchanged
                double[] parent = trunk ? null : stretch.get((int) l[0]);
                double from = trunk ? 0 : laneD(parent, sk, rm);
                if (parent != null) parent[6] = sk;                              // it ends here, splitting in two
                double cut = trunk ? (hi - lo) / 3 : (hi - lo) / 2;
                if (trunk) born.add(new double[] {-1, lo + cut, hi - cut, share / 3});
                for (int side = 0; side < 2; side++) {
                    double clo = side == 0 ? lo : hi - cut, chi = side == 0 ? lo + cut : hi;
                    double part = trunk ? share / 3 : share / 2;
                    int id = next++;
                    stretch.put(id, new double[] {l[0], part, sk, from, 0.5 * (clo + chi), Hash.unit(Hash.of(hs, 700 + id)) * 2 * Math.PI,
                        sEnd, BRAID_TURN * step});
                    born.add(new double[] {id, clo, chi, part});
                }
            }
            alive = born;
            if (trunkSplitsNow) trunkSplit = true;
        }
        // The stretches as courses, parents first (ids rise with the levels).
        for (java.util.Map.Entry<Integer, double[]> en : stretch.entrySet()) {
            double[] st = en.getValue();
            double s0 = st[2], s1 = st[6];
            List<Double> pts = new ArrayList<>();
            for (double s = s0; s >= s1 - 1e-9; s -= LANE_STEP) {
                double[] p = linePoint(line, s, laneD(st, s, rm));
                pts.add(p[0]);
                pts.add(p[1]);
            }
            double[] out = new double[7 + pts.size()];
            out[0] = head[0];
            out[1] = head[1];
            out[2] = st[1];
            out[3] = st[0];
            out[4] = s0;
            out[5] = 2;
            out[6] = en.getKey();
            for (int q = 0; q < pts.size(); q++) out[7 + q] = pts.get(q);
            if (pts.size() >= 4) lanes.add(out);
        }
    }

    /** Course points of braid lanes every LANE_STEP nodes. */
    static final double LANE_STEP = 0.25;

    /**
     * Side offset (nodes) of braid stretch st at s: from d0 where it split off,
     * moving out over its turn length (BRAID_TURN x its level's step) to its
     * fraction of BRAID_SPREAD x the funnel's half width, wandering
     * BRAID_WOBBLE once there.
     */
    private static double laneD(double[] st, double s, Room rm) {
        double b = Noise.smoothstep(0, 1, (st[2] - s) / st[7]);
        double target = st[4] * BRAID_SPREAD * rm.half(s, st[4] >= 0 ? 1 : -1) + b * BRAID_WOBBLE * Math.sin(2 * Math.PI * s / BRAID_WAVE + st[5]);
        return st[3] + (target - st[3]) * b;
    }

    /** Nodes upstream per e of narrowing: from wc at the coast to FUNNEL_HEAD at FUNNEL_UP x len up. */
    private static double funnelDecay(double wc, double len) {
        return FUNNEL_UP * len / Math.log(Math.max(1.5, wc / FUNNEL_HEAD));
    }

    /** The funnel's half width (nodes) at s along its line (see funnel). */
    private static double funnelHalf(double s, double wc, double decay) {
        return s >= 0 ? wc * Math.exp(-s / decay) : wc * Math.exp(-s / (2 * decay));
    }

    /** Soft membership: 1 inside distance r of a feature, 0 beyond r + 1 (nodes). */
    private static double within(double d, double r) {
        return 1.0 - Noise.smoothstep(r, r + 1.0, d);
    }

    /** Bird's foot: a lobe at the mouth and 2-4 fingers fanning out. */
    private static double birdsFoot(double along, double side, double len, long hs, double creeks) {
        // The lobe: an ellipse 0.2 x 0.3 of the length (it was 0.35 x 0.45, with
        // fingers 0.1 of the length wide and 0.75 rad apart at most: they merged
        // into one solid blob).
        double q = Math.hypot(along / (0.2 * len), side / (0.3 * len));
        double best = along > -0.5 ? within(q * 0.25 * len, 0.25 * len) : 0;
        int fingers = fingerCount(hs, creeks);
        double w = Math.max(0.6, FINGER_W * len), stem = 0;
        for (int f = 0; f < fingers; f++) {
            double[] fg = finger(hs, f, fingers, len);
            double a = fg[0], l = fg[1], b = fg[2];
            stem = Math.max(stem, b);
            double cx = Math.cos(a), cz = Math.sin(a);                 // in (along, side) coordinates, from (b, 0)
            double t = Noise.clamp((along - b) * cx + side * cz, 0, l);
            double d = Math.hypot(along - b - cx * t, side - cz * t);
            best = Math.max(best, within(d, w * (1.0 - 0.4 * t / l)));
        }
        // The stem down the axis (the main channel's land): past the last
        // branch point to MAIN_STEM of the length, as far out as the claws
        // reach, narrowing to its tip like them. (To the last branch point
        // only at first, 0.1-0.45 of the length: the main talon came out far
        // shorter than the others, the user.)
        stem = Math.max(stem, MAIN_STEM * len);
        double ts = Noise.clamp(along, 0, stem);
        best = Math.max(best, within(Math.hypot(along - ts, side), w * 1.2 * (1.0 - 0.4 * ts / stem)));
        return best;
    }

    /** The bird's foot's stem runs this share of the delta's length down its axis. */
    static final double MAIN_STEM = 0.85;

    /**
     * Number of bird's-foot fingers of the delta with hash hs, its river
     * carrying `creeks`: one more per doubling of the water from
     * FINGERS_CREEKS creeks (2 below it), plus 0 or 1 by chance, at most
     * FINGERS_MAX (the user, 2026-11-21: "more fingers if the river is
     * bigger"; 2 or 3 whatever the river before).
     */
    private static int fingerCount(long hs, double creeks) {
        int bySize = 2 + (int) Math.floor(Math.max(0, Math.log(creeks / FINGERS_CREEKS) / Math.log(2)));
        return Math.min(FINGERS_MAX, bySize + (Hash.unit(Hash.of(hs, 1)) < 0.5 ? 0 : 1));
    }

    /**
     * Finger f of `count`: {angle from the axis (radians), length (nodes),
     * where along the axis it branches off (nodes from the mouth)}; more
     * fingers fan a little wider. The branch points are staggered over
     * BRANCH_MIN .. BRANCH_MAX of the delta's length, so the delta branches
     * in steps, as bird's-foot deltas do (the user: the splits all happened
     * "at a single spot, many times it being in the middle of the ocean";
     * every finger started at the mouth before).
     */
    private static double[] finger(long hs, int f, int count, double len) {
        double spread = Math.min(FINGER_SPREAD_MAX, FINGER_SPREAD + 0.1 * Math.max(0, count - 3));
        double a = -spread + 2 * spread * (f + 0.5) / count + 0.25 * (Hash.unit(Hash.of(hs, 10 + f)) - 0.5) * 3 / Math.max(3, count);
        double b = len * (BRANCH_MIN + (BRANCH_MAX - BRANCH_MIN) * Hash.unit(Hash.of(hs, 30 + f)));
        return new double[] {a, len * (0.75 + 0.45 * Hash.unit(Hash.of(hs, 20 + f))) - 0.5 * b, b};
    }

    /** Cuspate: one smooth lobe, short and wide, pointed at the river. */
    private static double cuspate(double along, double side, double len) {
        if (along < -1) return 0;
        double reach = 0.55 * len * Math.pow(Math.max(0, 1.0 - Math.abs(side) / (1.1 * len)), 0.8);
        return within(Math.max(0, along - reach), 0) * (Math.abs(side) < 1.1 * len ? 1 : 0);
    }

    /** Tidal: flats along the coast either side of a widening mouth, and islands long along the flow inside it. */
    private static double tidal(double along, double side, double len, long hs) {
        double best = 0;
        // The funnel widens seaward, as funnel() carves it (0.25 x the length
        // plus half a node per node before: next to no growth).
        double mouthHalf = funnelHalf(-Math.max(0, along), FUNNEL_COAST * len, funnelDecay(FUNNEL_COAST * len, len));
        if (along < 0.3 * len && Math.abs(side) > mouthHalf && Math.abs(side) < 0.9 * len) best = within(Math.max(0, along - 0.15 * len), 0.5);
        int islands = 2 + (int) (Hash.unit(Hash.of(hs, 2)) * 3);
        for (int k = 0; k < islands; k++) {
            double ca = len * (0.25 + 0.55 * Hash.unit(Hash.of(hs, 30 + k)));
            double cs = (k % 2 == 0 ? 1 : -1) * len * 0.3 * Hash.unit(Hash.of(hs, 40 + k));
            double ra = Math.max(1.5, 0.22 * len), rs = Math.max(1.0, 0.08 * len);
            double q = Math.hypot((along - ca) / ra, (side - cs) / rs);
            best = Math.max(best, within(q * rs, rs));
        }
        return best;
    }
}
