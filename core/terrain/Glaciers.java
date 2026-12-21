package core.terrain;

import core.rivers.FlowField;
import core.rivers.FlowRouter;

/**
 * Ice-age glaciers and the valleys they carved (the user, 2026-12-11: "lets
 * go with fjords, glaciers and glacial valleys ... generous ice age, all world
 * types").
 *
 * Fjords: a glacier still carrying ice where it reached the sea cut its
 * trough below the sea's level near the coast (FJORD_REACH), as deep as it
 * cuts anywhere (at most FJORD_DEPTH_MAX below the sea), so the sea floods the valley as far up as
 * its floor lies below sea level: a long narrow inlet between the trough's
 * steep walls, deepest inside and shallower at the mouth, where the trough
 * meets the shallow sea floor off the coast (the sill). Only where the
 * mountains along the coast stand high (the cut is half the valley's own
 * depth): low coasts under the ice get no fjords. Hollows dug by glaciers
 * that melted before the sea keep their floors above it (FLOOR_MIN: lakes,
 * not pockets of sea inland). The routing then takes the fjord as sea: rivers
 * end at its head or fall into it from the hanging valleys.
 *
 * In a colder past (ICE_AGE_COOLING below today's climate) snow piled up
 * above the snowline (FROZEN_LINE, from each node's temperature at its own
 * height) and melted below it. The ice flowed down the land's drainage, as
 * the rivers do, gathering snow on the way and melting further down, so each
 * glacier is a tree of ice ending where it has all melted. Where it flowed it
 * ground the river's V-shaped valley into a U: a flat floor FLOOR_PER x
 * flow^0.4 nodes wide either side, cut DEPTH_PER x flow^0.3 base blocks below
 * the old valley floor, and steep walls (WALL_STEEP) up to the old ground.
 * Big glaciers cut deeper than the small ones feeding them, so side valleys
 * end high on the main valley's wall (hanging valleys: the rivers fall from
 * them), and their floors sink where big glaciers join (overdeepened
 * basins: the lake code fills them, ribbon lakes). Cirques only at the
 * heads of the branches that carved (cirque), not at every snowy summit.
 *
 * All on the region's node grid in base blocks, after the river erosion
 * (plate worlds: on the extended erosion grid, RegionGenerator.erodeExtended,
 * so neighbouring regions carve alike and the cross-fade hides the rest).
 * Every input is a global function of the node, so it is deterministic.
 */
public final class Glaciers {
    private Glaciers() {}

    /** How much colder the ice age was than today (vanilla temperature units; frozen is -0.45, 0.1 is about 19 base blocks of height). Generous. */
    static final double ICE_AGE_COOLING = 0.3;
    /** Snow piles up where the ice-age temperature at the node is below this, melts above it (the snowline). */
    static final double FROZEN_LINE = -0.45;
    /** Ice gained per node and unit of temperature below the snowline, times SNOW_BASE + humidity. */
    static final double SNOW_GAIN = 1.0, SNOW_BASE = 0.3;
    /** Ice lost per node and unit of temperature above the snowline (melting is fast: tongues reach a little way below the snowline). */
    static final double MELT = 3.0;
    /** Ice flow (in snow-node units) from which a glacier carves its valley. */
    static final double FLOW_MIN = 4.0;
    /** Floor half width, nodes: FLOOR_PER x flow^0.4, at most FLOOR_MAX. */
    static final double FLOOR_PER = 0.25, FLOOR_MAX = 4.0;
    /**
     * Only glaciers carrying at least this much ice carve (the trunks): under an
     * ice sheet nearly every node carries some, and stamping them all ground
     * the whole country flat (the user, 2026-12-11: "very flat planes hundreds
     * of blocks wide").
     */
    static final double CARVE_MIN = 60.0;
    /** Depth below the old valley floor, base blocks: DEPTH_PER x flow^0.3, at most DEPTH_MAX. */
    static final double DEPTH_PER = 6.0, DEPTH_MAX = 70.0;
    /** Walls: base blocks above the floor at d nodes past its edge, WALL_STEEP x d^2 (16 blocks a node: 3 nodes out, 36 base blocks up). */
    static final double WALL_STEEP = 10.0;
    /** Fjords: a narrow channel (floor half width at most FJORD_HALF nodes) between still steeper walls. */
    static final double FJORD_HALF = 0.5, FJORD_WALL = 30.0;
    /**
     * The cut is at most RELIEF_SHARE of the valley's own depth: how far the
     * highest ground within RELIEF_R nodes stands above the valley floor. So
     * mountain valleys get deep troughs, low country only a light scour.
     * (Without it the ice sheets over low country cut it flat down to the sea's
     * level, 500 blocks of plain at y 64 where hills of 80 to 130 had been.)
     */
    static final double RELIEF_SHARE = 0.5;
    /** Nor, out of fjords, more than HEIGHT_SHARE of the valley's height above the sea (no plains at the sea's level along the coasts). */
    static final double HEIGHT_SHARE = 0.5;
    static final int RELIEF_R = 12;
    /**
     * Out of fjords, the ice age carved only among mountains: not at all where the highest
     * ground within RELIEF_R nodes stands under ALPINE_RELIEF0 base blocks over the valley,
     * fully from ALPINE_RELIEF1 (the user, 2026-12-12: "most ice-age glaciers or low glacial
     * carving can be removed (too common)"; it scoured about 6 % of all land).
     */
    static final double ALPINE_RELIEF0 = 70.0, ALPINE_RELIEF1 = 140.0;
    /**
     * The floor of a glacier that melted before the sea stays at least this high above it
     * (base blocks). Half a block over a whole one: at 2.0 the rivers on such a floor took
     * level 2 from its nodes while the ground's fine noise between them dipped to 1.8, so
     * the land stood a block under every river's water (the user, 2026-12-19, seed
     * 8103489520678598955 at -5466 -9818: "rivers ... all 1 block higher than surrounding
     * terrain").
     */
    static final double FLOOR_MIN = 2.5;
    /**
     * Fjords: how deep below the sea a glacier that reached it may cut, base
     * blocks: none where the trough's lower wall (confined) stands under
     * FJORD_HIGH0 (low coasts under the ice sheets stay land, lightly scoured),
     * rising to FJORD_DEPTH_MAX where it stands FJORD_HIGH0 + FJORD_HIGH_SPAN.
     */
    static final double FJORD_DEPTH_MAX = 60.0, FJORD_HIGH0 = 40.0, FJORD_HIGH_SPAN = 80.0;
    /**
     * A fjord reaches at most FJORD_REACH nodes up the ice's path from the sea,
     * its floor rising back to the sea's level over the last FJORD_HEAD share,
     * and only as one trough from the sea: a node goes below the sea only if the
     * node the ice flowed on to is sea or goes below it too (no basins of sea
     * inland under the ice sheets).
     */
    static final double FJORD_REACH = 90.0, FJORD_HEAD = 0.3;
    /**
     * The mouth: a fjord is at least SILL_MIN below the sea and deepens inland
     * by at most SILL_SLOPE base blocks a node (shallow at the mouth, the sill).
     */
    static final double SILL_MIN = 3.0, SILL_SLOPE = 4.0, SILL_NODES = 12.0;
    /** How far to each side a fjord looks for its walls (confined), nodes. */
    static final int CONFINE_R = 10;
    /** Only big outlet glaciers cut fjords (the many small ice streams of an ice sheet's edge, side by side, cut one wide bay). */
    static final double FJORD_FLOW = 80.0;
    /** What carve found: ice flow and the depth cut at each node (base blocks). */
    public record Result(float[] flow, float[] cut, Today ice) {}

    /**
     * Carves the glacial valleys into h (w x w nodes, base blocks, sea below 0;
     * nodes with fixed true and sea nodes are left as they are). humid: 0 .. 1
     * per node; (gi0, gj0): global index of node (0, 0); salt, ox, oz: the
     * routing's (FlowRouter.route).
     */
    public static Result carve(long seed, WorldSettings s, int w, float[] h, float[] cont, boolean[] fixed, float[] humid,
                               long gi0, long gj0, long salt, long ox, long oz) {
        int ww = w * w;
        float[] flow = new float[ww], cut = new float[ww];
        // Ice gained (+) or lost (-) at each node in the ice age.
        float[] bal = new float[ww];
        boolean any = false;
        for (int j = 0; j < w; j++)
            for (int i = 0; i < w; i++) {
                int k = j * w + i;
                if (cont[k] <= 0 || h[k] <= 0) continue;
                double t = ClimateModel.seaLevelTemperature(seed, s, gi0 + i + 0.5, gj0 + j + 0.5)
                    - WorldModel.altitudeCooling(h[k]) - ICE_AGE_COOLING;
                double d = FROZEN_LINE - t;
                bal[k] = (float) (d > 0 ? SNOW_GAIN * d * (SNOW_BASE + humid[k]) : MELT * d);
                if (d > 0) any = true;
            }
        if (!any) return new Result(flow, cut, null);                 // nor today (colder then)
        // The ice flows down the drainage, upstream first.
        FlowField f = FlowRouter.route(w, w, h, salt, null, ox, oz);
        float[] in = new float[ww];
        int[] order = f.order;
        for (int q = order.length - 1; q >= 0; q--) {
            int k = order[q];
            double v = Math.max(0, in[k] + bal[k]);
            flow[k] = (float) v;
            int r = f.receiver[k];
            if (r >= 0) in[r] += (float) v;
        }
        float[] h0 = h.clone(), out = h.clone();
        float[] high = maxAround(w, h0, cont, RELIEF_R);
        // Fjords: how far below the sea each node's floor may go (0: not at all). First the
        // glaciers' paths in from the sea (downstream first, up to FJORD_REACH), each node's own
        // call for depth from the mountains round it (own); then, upstream first, the most any
        // node further up the same fjord calls for (up): a fjord runs in from the sea only to
        // mountains, crossing low coast on the way, and none leads in through low country alone.
        float[] along = new float[ww], own = new float[ww], up = new float[ww], below = new float[ww];
        boolean[] chain = new boolean[ww], mtn = new boolean[ww];
        float[] low = new float[ww];
        for (int k : order) {
            int r = f.receiver[k];
            if (flow[k] < FJORD_FLOW || r < 0 || cont[k] <= 0 || h0[k] <= 0) continue;
            boolean sea = f.isOcean(r);
            if (!sea && !chain[r]) continue;
            along[k] = (sea ? 0 : along[r]) + (float) Math.hypot(k % w - r % w, k / w - r / w);
            double head = Math.min(1, (FJORD_REACH - along[k]) / (FJORD_HEAD * FJORD_REACH));
            if (head <= 0) continue;
            own[k] = (float) (FJORD_DEPTH_MAX * head * Math.min(1, Math.max(0, (confined(w, h0, cont, k, r) - FJORD_HIGH0) / FJORD_HIGH_SPAN)));
            // Low coast before the mountains: at most SILL_NODES of it (a glacier wandering through
            // low country to the sea looped its channel round into one wide bay).
            mtn[k] = own[k] > 0 || (!sea && mtn[r]);
            low[k] = mtn[k] ? 0 : (sea ? 0 : low[r]) + (float) Math.hypot(k % w - r % w, k / w - r / w);
            if (low[k] > SILL_NODES) continue;
            chain[k] = true;
        }
        for (int q = order.length - 1; q >= 0; q--) {
            int k = order[q];
            if (!chain[k]) continue;
            up[k] = Math.max(up[k], own[k]);
            int r = f.receiver[k];
            if (r >= 0 && chain[r]) up[r] = Math.max(up[r], up[k]);
        }
        for (int k : order) {
            if (!chain[k] || up[k] <= 0) continue;
            int r = f.receiver[k];
            boolean sea = !chain[r];
            double len = along[k] - (sea ? 0 : along[r]);
            below[k] = (float) Math.max(SILL_MIN, Math.min(up[k], (sea ? 0 : below[r]) + SILL_SLOPE * len));
        }
        // Valleys: every node carrying enough ice stamps its U across the grid.
        if (s.glacialValleys) {
            // Out of fjords only among mountains (ALPINE_RELIEF0 .. 1 of relief round it), and then on
            // down the whole path of that glacier, however low the country it crosses (the user,
            // 2026-12-12: "if a big range carving is present, keep the glacial carvings along its path").
            float[] gate = new float[ww], floor = new float[ww];
            boolean[] cv = new boolean[ww];
            for (int k = 0; k < ww; k++) {
                if (flow[k] < CARVE_MIN) continue;
                double rel = Math.max(0, Math.min(1, (high[k] - h0[k] - ALPINE_RELIEF0) / (ALPINE_RELIEF1 - ALPINE_RELIEF0)));
                gate[k] = (float) (rel * rel * (3 - 2 * rel));
            }
            for (int q = order.length - 1; q >= 0; q--) {
                int k = order[q], r = f.receiver[k];
                if (flow[k] >= CARVE_MIN && r >= 0 && flow[r] >= CARVE_MIN) gate[r] = Math.max(gate[r], gate[k]);
            }
            for (int k = 0; k < ww; k++) {
                if (flow[k] < CARVE_MIN) continue;
                boolean fjord = below[k] > 0;
                double depth = Math.min(Math.min(DEPTH_MAX, DEPTH_PER * Math.pow(flow[k], 0.3)), RELIEF_SHARE * Math.max(0, high[k] - h0[k]));
                if (!fjord) {
                    depth = Math.min(depth, HEIGHT_SHARE * h0[k]) * gate[k];
                    if (depth < 1) continue;
                }
                // A fjord's trough goes right down to its depth below the sea, through the mountains (not only where the valley was low already).
                floor[k] = (float) (fjord ? Math.min(-below[k], h0[k] - depth) : Math.max(FLOOR_MIN, h0[k] - depth));
                cv[k] = floor[k] < h0[k];
            }
            profile(w, f, order, flow, h0, cv, floor, below);
            for (int k = 0; k < ww; k++) {
                if (!cv[k]) continue;
                boolean fjord = below[k] > 0;
                double floorHalf = Math.min(fjord ? FJORD_HALF : FLOOR_MAX, FLOOR_PER * Math.pow(flow[k], 0.4));
                double steep = fjord ? FJORD_WALL : WALL_STEEP, reach = Math.sqrt(300.0 / steep);   // walls up to 300 base blocks
                double cutHere = h0[k] - floor[k];
                stamp(w, h0, out, cont, fixed, k % w, k / w, floorHalf, floorHalf + reach, floor[k], steep, ACROSS_CUT * cutHere + ACROSS_EXTRA, false);
            }
        }
        if (s.glacialValleys) openFjords(w, out, cont, fixed, f, below);
        // Cirques where the ice age's glaciers began: the head of each branch that carved.
        if (s.glacialValleys) {
            boolean[] on = new boolean[ww];
            for (int k = 0; k < ww; k++) on[k] = cont[k] > 0 && h0[k] > 0;
            float[] base = out.clone();
            for (int k : heads(f, flow, on, w, FLOW_MIN, CARVE_MIN, CIRQUE_FLOW_AGE))
                cirque(w, h0, base, out, cont, fixed, k, f, seed, gi0, gj0);
        }
        for (int k = 0; k < ww; k++) h[k] = out[k];
        Today t = s.glaciers ? today(seed, s, w, h, cont, humid, gi0, gj0, salt, ox, oz) : null;
        // ... and where today's begin (their ice keeps its thickness over the hollow).
        if (t != null && t.heads().length > 0) {
            float[] base = h.clone();
            for (int k : t.heads()) cirque(w, base, base, h, cont, fixed, k, f, seed, gi0, gj0);
        }
        for (int k = 0; k < ww; k++) cut[k] = h0[k] - h[k];
        return new Result(flow, cut, t);
    }

    /**
     * A glacier's trough falls steadily down its path, level from side to side
     * (the user, 2026-12-12: "the glacial valley height kepts going up and down,
     * and having quite a difference of altitute from left to right, irl these
     * flow downhill with pretty much the same height left to right"). Each
     * node's own floor (its old valley floor less its cut) went up and down
     * with the cut, which follows the mountains round it. So, down the ice's
     * path: no floor higher than the floor above it less FLOOR_FALL a node
     * (deeper there, at most PATH_CUT_MAX under the old ground), then averaged
     * along the main stream PROFILE_PASSES times, then again never higher than
     * above. Across the trough the floor is cut level out to its edge, cutting
     * the valley's sides by up to ACROSS_CUT x the cut at its middle +
     * ACROSS_EXTRA (only the cut at its middle: one side of the valley stood
     * that much higher than the other).
     */
    static final double FLOOR_FALL = 0.4, PATH_CUT_MAX = 100.0, ACROSS_CUT = 1.6, ACROSS_EXTRA = 8.0;
    static final int PROFILE_PASSES = 4;

    private static void profile(int w, FlowField f, int[] order, float[] flow, float[] h0, boolean[] cv, float[] floor, float[] below) {
        int ww = w * w;
        int[] best = new int[ww];
        java.util.Arrays.fill(best, -1);
        downhill(w, f, order, flow, h0, cv, floor, below);
        for (int k = 0; k < ww; k++) {
            int r = f.receiver[k];
            if (cv[k] && r >= 0 && cv[r] && (best[r] < 0 || flow[k] > flow[best[r]])) best[r] = k;
        }
        for (int pass = 0; pass < PROFILE_PASSES; pass++) {
            float[] nx = floor.clone();
            for (int k = 0; k < ww; k++) {
                if (!cv[k]) continue;
                int r = f.receiver[k], u = best[k];
                double dn = r >= 0 && cv[r] ? floor[r] : floor[k], upv = u >= 0 ? floor[u] : floor[k];
                double v = Math.min(h0[k] - 1, (2 * floor[k] + dn + upv) / 4);
                if (below[k] > 0) v = Math.min(v, -below[k]);
                nx[k] = (float) v;
            }
            System.arraycopy(nx, 0, floor, 0, ww);
        }
        downhill(w, f, order, flow, h0, cv, floor, below);
    }

    /** No floor higher than the one above it on the ice's path, less FLOOR_FALL a node (carving on where the path's own cut had stopped). */
    private static void downhill(int w, FlowField f, int[] order, float[] flow, float[] h0, boolean[] cv, float[] floor, float[] below) {
        for (int q = order.length - 1; q >= 0; q--) {
            int k = order[q], r = f.receiver[k];
            if (!cv[k] || r < 0 || flow[r] < CARVE_MIN || h0[r] <= 0 || f.isOcean(r)) continue;
            double want = floor[k] - FLOOR_FALL * step(w, k, r);
            if (below[r] <= 0) want = Math.max(Math.max(FLOOR_MIN, want), h0[r] - PATH_CUT_MAX);
            if (cv[r] ? want < floor[r] : want < h0[r]) {
                floor[r] = (float) want;
                cv[r] = true;
            }
        }
    }

    /**
     * Cirques (back at the user's word, 2026-12-11: "add cirques back, but only
     * where glaciers began/begin, not at random"): a bowl CIRQUE_R nodes across
     * at the head of each glacier, CIRQUE_DEPTH deep at most (CIRQUE_SHARE of the
     * head's height), steep at its rim; only in mountains (CIRQUE_H). Not
     * within CIRQUE_GAP nodes of another.
     */
    static final double CIRQUE_R = 2.5, CIRQUE_DEPTH = 18.0, CIRQUE_SHARE = 0.2, CIRQUE_H = 80.0;
    /** Ice-age heads: the bowl sits where the branch has gathered CIRQUE_FLOW_AGE (a little below the very top). */
    static final double CIRQUE_FLOW_AGE = 12.0;

    /**
     * Each cirque its own shape (the user, 2026-12-12: the glacial lakes all had
     * one shape, round bowls whose curves ran on either side of an arete): an
     * amphitheatre opening down the valley (the way its ice flowed, turned by up
     * to CIRQUE_TURN radians), its steep headwall CIRQUE_HEAD of its radius
     * behind the middle and its floor running out CIRQUE_OUT of it downhill,
     * the radius, width and depth drawn per cirque, the rim wavy (two lobes
     * drawn per cirque, not a noise shared by its neighbours).
     */
    static final double CIRQUE_HEAD = 0.7, CIRQUE_OUT = 1.35, CIRQUE_TURN = 0.45;

    private static void cirque(int w, float[] h0, float[] base, float[] out, float[] cont, boolean[] fixed, int k,
                               FlowField f, long seed, long gi0, long gj0) {
        if (h0[k] < CIRQUE_H) return;
        int ci = k % w, cj = k / w;
        long hs = core.util.Hash.of(seed ^ 0x43495251L, gi0 + ci, gj0 + cj);
        double[] u = new double[7];
        for (int q = 0; q < u.length; q++) { hs = core.util.Hash.mix(hs); u[q] = core.util.Hash.unit(hs); }
        int r = f == null ? -1 : f.receiver[k];
        double ang = r >= 0 && r != k ? Math.atan2(r / w - cj, r % w - ci) : u[0] * 2 * Math.PI;
        ang += CIRQUE_TURN * (2 * u[1] - 1);
        double dx = Math.cos(ang), dz = Math.sin(ang);
        double rad = CIRQUE_R * (0.75 + 0.5 * u[2]), across = 0.7 + 0.5 * u[3];
        double depth = Math.min(CIRQUE_DEPTH, CIRQUE_SHARE * h0[k]) * (0.65 + 0.55 * u[4]);
        double ph1 = u[5] * 2 * Math.PI, ph2 = u[6] * 2 * Math.PI;
        double floor = base[k] - depth;
        int R = (int) Math.ceil(rad * CIRQUE_OUT * 1.25);
        for (int j = Math.max(0, cj - R); j <= Math.min(w - 1, cj + R); j++)
            for (int i = Math.max(0, ci - R); i <= Math.min(w - 1, ci + R); i++) {
                int m = j * w + i;
                if (cont[m] <= 0 || base[m] <= 0 || (fixed != null && fixed[m])) continue;
                double ox = i - ci, oz = j - cj, a = ox * dx + oz * dz, c = -ox * dz + oz * dx;
                double ra = a < 0 ? rad * CIRQUE_HEAD : rad * CIRQUE_OUT;
                double th = Math.atan2(c, a);
                double rho = Math.hypot(a / ra, c / (rad * across)) * (1 + 0.14 * Math.sin(2 * th + ph1) + 0.08 * Math.sin(3 * th + ph2));
                if (rho >= 1) continue;
                double p = floor + (base[m] - floor) * rho * rho;
                p = Math.max(p, base[m] - depth);
                if (p < out[m]) out[m] = (float) p;
            }
    }

    /** Branch heads closer than this (nodes) to one already taken get no cirque of their own. */
    static final double CIRQUE_GAP = 4.0;

    /**
     * Where the branches of a tree of ice begin: tips (on, flow at least tip,
     * no node flowing in that has as much) whose own branch (down the main
     * stem: each node the biggest of those flowing into the next) gathers at
     * least reach before a bigger one takes it in. The node returned is the
     * first on the branch with at least at (the tip itself if at <= tip).
     */
    static int[] heads(FlowField f, float[] flow, boolean[] on, int w, double tip, double reach, double at) {
        int ww = flow.length;
        int[] best = new int[ww];
        java.util.Arrays.fill(best, -1);
        boolean[] fed = new boolean[ww];
        for (int k = 0; k < ww; k++) {
            int r = f.receiver[k];
            if (!on[k] || r < 0) continue;
            if (best[r] < 0 || flow[k] > flow[best[r]]) best[r] = k;
            if (flow[k] >= tip) fed[r] = true;
        }
        java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
        for (int k = 0; k < ww; k++) {
            if (!on[k] || flow[k] < tip || fed[k]) continue;
            int cur = k, at0 = flow[k] >= at ? k : -1;
            boolean ok = flow[k] >= reach;
            for (int st = 0; st < ww && !ok; st++) {
                int r = f.receiver[cur];
                if (r < 0 || !on[r] || best[r] != cur) break;
                cur = r;
                if (at0 < 0 && flow[cur] >= at) at0 = cur;
                ok = flow[cur] >= reach;
            }
            if (!ok || at0 < 0) continue;
            boolean near = false;
            for (int q : out) if (Math.hypot(q % w - at0 % w, q / w - at0 / w) < CIRQUE_GAP) { near = true; break; }
            if (!near) out.add(at0);
        }
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    /*
     * Today's glaciers (GlacierIce lays them into the chunks), of two kinds.
     *
     * Valley glaciers: the same flow of ice down the drainage as the ice age's,
     * in today's climate (snow piles up where today's temperature at the node
     * is below TODAY_LINE, on mountains), on the ground as the ice age left it.
     * Only big ice streams show, rivers of ice down the valleys: nodes carrying
     * at least ICE_MIN whose trunk (the most ice further down the same stream)
     * reaches GLACIER_MIN; not every cold summit (the user, 2026-12-11). Each
     * such node lays a ribbon of ice along the valley floor, ICE_PER x
     * flow^0.35 thick (at most ICE_MAX), but never standing over its valley
     * (the user, 2026-12-11: "very often is much higher than the valley it is
     * in (sometimes it isnt even in a valley)"): at most FIT of the lower of
     * the valley's two walls, FLAT_ICE where there are none. Each glacier
     * melts back by its own stage (like the mod's young and old volcanoes): up
     * to RETREAT of its length from the farthest its ice reaches today (by today's
     * climate and its size, stage), leaving moraine ground below its snout, and it
     * thins to its snout over TAPER nodes. Where a glacier still reaches the
     * sea it ends in a cliff of ice, at most TONGUE_NODES over the water, and
     * breaks into icebergs (finish). Moraines (lines): recessional ones where it stood still
     * as it melted back, near today's ice (no end moraines).
     *
     * Ice sheets (the user, 2026-12-11: "continental glaciers like
     * antartica"): where the climate itself is polar (sea-level temperature
     * under SHEET_LINE) the land lies under one dome of ice, rising DOME_A x
     * sqrt(distance in from its edge) over the smoothed ground (the distance
     * counts up to DOME_NODES), the highest peaks standing out of it; off its
     * coasts where the sea is colder still, an ice shelf SHELF_NODES out.
     */
    /** Today's snowline (temperature at the node's height). -0.35 and ICE_ELEV0 120 until the user asked for more valley glaciers than ice sheets (2026-12-12): about 2.8 times as much valley ice. */
    static final double TODAY_LINE = -0.25;
    /** ... and on mountains: the margin is at most (height - ICE_ELEV0) / ICE_ELEV_SCALE (base blocks; cold lowlands gather no ice sheets). */
    static final double ICE_ELEV0 = 100.0, ICE_ELEV_SCALE = 200.0;

    /** Today's snowline margin at a node: positive gathers snow, negative melts. t: sea-level temperature, h: base blocks. */
    static double todayMargin(double t, double h) {
        return Math.min(TODAY_LINE - (t - WorldModel.altitudeCooling(Math.max(0, h))), (h - ICE_ELEV0) / ICE_ELEV_SCALE);
    }
    /**
     * Below the snowline ice melts faster the milder the land it has flowed down
     * to (the user, 2026-12-12: "some of them keep going to far in "warm" land, I
     * feel like you gotta make them smelt faster unless it is really cold"; half
     * of all valley ice lay on taiga-cold land and 6 % on temperate): up to
     * 1 + WARM_MELT times as fast, from land at WARM_FROM (the frozen biomes'
     * edge, raw temperature at its height) to WARM_FROM + WARM_SPAN (12, 13 times as fast, until the user
     * asked for 8 times, 2026-12-12).
     */
    static final double WARM_MELT = 7.0, WARM_FROM = -0.66, WARM_SPAN = 0.3;

    static double warmMelt(double tsl, double h) {
        double t = (tsl - WorldModel.altitudeCooling(Math.max(0, h)) - WARM_FROM) / WARM_SPAN;
        t = Math.max(0, Math.min(1, t));
        return 1 + WARM_MELT * t * t * (3 - 2 * t);
    }
    static final double ICE_MIN = 8.0, GLACIER_MIN = 60.0;
    /** Valley ice's surface stays at least SUMMIT_CLEAR base blocks under the highest ground within SUMMIT_R nodes (no ice on the summits). */
    static final double SUMMIT_CLEAR = 30.0;
    static final int SUMMIT_R = 4;
    /** Today's snow gained per node and unit below the snowline (x SNOW_BASE + humidity), and melted per unit above it. */
    static final double TODAY_GAIN = 6.0, TODAY_MELT = 1.5;
    static final double ICE_PER = 5.0, ICE_MAX = 40.0;
    static final double ICE_HALF_PER = 0.3, ICE_HALF_MAX = 3.0, ICE_EDGE = 12.0;
    /** The ice's surface at most FIT of the way up the lower valley wall (within the ribbon's half width + WALL_LOOK nodes), FLAT_ICE base blocks where the walls are lower. */
    static final double FIT = 0.6, FLAT_ICE = 4.0;
    static final int WALL_LOOK = 3;
    /** A glacier melts back by up to RETREAT of its length (its stage, 0 .. 1, see stage), and thins over TAPER nodes to its snout. */
    static final double RETREAT = 0.7, TAPER = 8.0;
    /**
     * How far a glacier has melted back since it stood at its farthest, 0 .. 1 of RETREAT, from today's
     * conditions, not by chance (the user, 2026-12-12: "how much of a glacier remains today shouldn't be a
     * sample random value, rather try using current parameters"): more the milder the land at its farthest
     * snout (as warmMelt: from WARM_FROM over WARM_SPAN), more for small glaciers (they answer a warmer
     * climate fast; big ones slowly: by the most ice it carries, from GLACIER_MIN to STAGE_BIG), less where
     * snow is plentiful (humidity). STAGE_BASE + STAGE_WARM x mild + STAGE_SMALL x small - STAGE_WET x (humid - 0.5).
     */
    static final double STAGE_BASE = 0.15, STAGE_WARM = 0.5, STAGE_SMALL = 0.4, STAGE_WET = 0.5, STAGE_BIG = 1500.0;

    static double stage(double tsl, double h, double humid, double most) {
        double mild = Math.max(0, Math.min(1, (tsl - WorldModel.altitudeCooling(Math.max(0, h)) - WARM_FROM) / WARM_SPAN));
        double big = Math.max(0, Math.min(1, Math.log(Math.max(1, most / GLACIER_MIN)) / Math.log(STAGE_BIG / GLACIER_MIN)));
        return Math.max(0, Math.min(1, STAGE_BASE + STAGE_WARM * mild + STAGE_SMALL * (1 - big) - STAGE_WET * (humid - 0.5)));
    }
    /** A glacier at the sea: its cliff at most TONGUE_NODES nodes out over the water. */
    static final double TONGUE_PER = 0.15, TONGUE_NODES_MAX = 2.0;
    /** The front over the water: each step LOBE_STEP nodes out, LOBE_SPREAD of the ice's half width wider than the last. */
    static final double LOBE_STEP = 0.6, LOBE_SPREAD = 0.6;
    /** Moraine lines: half width and height in blocks (recessional). No end or medial moraines (taken out, the user, 2026-12-13: "they dont look good now and will be left for the future"). */
    static final double REC_W = 4.0, REC_H = 3.0;
    /** Moraine lines only this many nodes at most down the old path from today's snout (about 95 blocks). */
    static final double MORAINE_REACH = 6.0;
    /** Line pieces: x0, z0, x1, z1 (global node coordinates), kind, half width, height (blocks). */
    public static final int LINE_SIZE = 7, LINE_RIDGE = 0, LINE_MEDIAL = 1, LINE_FIELD = 2;
    /**
     * The moraine ground a glacier left melting back: down its old path from today's snout, as far as it once
     * reached but FORE_NODES at most (about 200 blocks; 4 until the user, 2026-12-13: "the moraine terain should
     * spread a bit farther (0 to 200) beyond where the glacier currently stopped ... a coating of the u valley in
     * rock"), its width falling to 1 - FORE_FADE of the ice's at its end, its last FORE_RAGGED share patchy.
     */
    static final double FORE_NODES = 12.5, FORE_FADE = 0.3, FORE_RAGGED = 0.3;
    /**
     * Ice sheets: sea-level temperature under SHEET_LINE (fully so SHEET_RAMP under it); the dome. Only the
     * coldest landmasses, about 2 to 3 % of regions (-0.62 at first iced seed 1's spawn, theme -0.71; the user,
     * 2026-12-11: make polar landmasses rarer). -0.85 until 2026-12-12 (the user: "continental glaciers can be a tiny bit
     * rarer"): about two thirds as much sheet.
     */
    static final double SHEET_LINE = -0.86, SHEET_RAMP = 0.08, DOME_A = 10.0, DOME_NODES = 48.0;
    static final int SHEET_SMOOTH = 8;
    /** ... by the landmass's climate with only this share of the local wobble (ClimateModel.steadyTemperature): one dome, not patches. */
    static final double SHEET_WOBBLE = 0.25;
    /** Ice shelves: where the sea is under SHELF_LINE, SHELF_NODES out from the sheet, SHELF_TOP base blocks over the water. */
    static final double SHELF_LINE = -0.89, SHELF_TOP = 8.0;
    static final int SHELF_NODES = 6;
    /** A shelf's reach varies along its front between SHELF_REACH_MIN and SHELF_REACH_MAX x SHELF_NODES, by noise SHELF_WAVE nodes across (and a finer octave). */
    static final double SHELF_REACH_MIN = 0.3, SHELF_REACH_MAX = 1.5, SHELF_WAVE = 7.0;

    /** How far (nodes) an ice shelf reaches out over the sea at global node (gi, gj). */
    static double shelfReach(long seed, long gi, long gj) {
        double n = 0.7 * core.util.Noise.simplex(seed ^ 0x5348454CL, gi / SHELF_WAVE, gj / SHELF_WAVE)
                 + 0.3 * core.util.Noise.simplex(seed ^ 0x53484532L, gi / (SHELF_WAVE * 0.35), gj / (SHELF_WAVE * 0.35));
        double u = Math.max(0, Math.min(1, 0.5 + 0.5 * n / 0.7));
        return SHELF_NODES * (SHELF_REACH_MIN + (SHELF_REACH_MAX - SHELF_REACH_MIN) * u);
    }
    /** today's value where no glacier's surface comes near (base blocks over the ground). */
    public static final float NO_ICE = -100f;

    /**
     * Today's glaciers on a grid: ex, how far their surface stands over each
     * node's ground (base blocks; over the sea, over its level), NO_ICE where
     * none comes near; sheet, 1 where an ice sheet or shelf may lie over the
     * sea; lines, the moraines (LINE_SIZE floats a piece); heads, the grid
     * nodes where valley glaciers begin (cirques).
     */
    public record Today(float[] ex, float[] sheet, float[] lines, int[] heads) {}

    /** Null if no node is cold enough. */
    static Today today(long seed, WorldSettings s, int w, float[] h, float[] cont, float[] humid,
                       long gi0, long gj0, long salt, long ox, long oz) {
        int ww = w * w;
        float[] bal = new float[ww], tsl = new float[ww], tsh = new float[ww];
        boolean any = false, anySheet = false;
        for (int j = 0; j < w; j++)
            for (int i = 0; i < w; i++) {
                int k = j * w + i;
                tsl[k] = (float) ClimateModel.seaLevelTemperature(seed, s, gi0 + i + 0.5, gj0 + j + 0.5);
                tsh[k] = (float) ClimateModel.steadyTemperature(seed, s, gi0 + i + 0.5, gj0 + j + 0.5, SHEET_WOBBLE);
                if (cont[k] <= 0 || h[k] <= 0) continue;
                if (tsh[k] < SHEET_LINE) anySheet = true;
                double d = todayMargin(tsl[k], h[k]);
                bal[k] = (float) (d > 0 ? TODAY_GAIN * d * (SNOW_BASE + humid[k]) : TODAY_MELT * d * warmMelt(tsl[k], h[k]));
                if (d > 0) any = true;
            }
        if (!any && !anySheet) return null;
        float[] ex = new float[ww], sheet = new float[ww];
        java.util.Arrays.fill(ex, NO_ICE);
        java.util.ArrayList<float[]> lines = new java.util.ArrayList<>();
        int[] heads = new int[0];
        if (anySheet) sheets(seed, w, h, cont, tsh, ex, sheet, gi0, gj0);
        if (any) heads = valleys(seed, w, h, cont, bal, tsl, humid, ex, lines, gi0, gj0, salt, ox, oz);
        float[] l = new float[lines.size() * LINE_SIZE];
        for (int q = 0; q < lines.size(); q++) System.arraycopy(lines.get(q), 0, l, q * LINE_SIZE, LINE_SIZE);
        return new Today(ex, sheet, l, heads);
    }

    /** The ice sheets and their shelves into ex (sheet: 1 where they may lie over the sea). */
    private static void sheets(long seed, int w, float[] h, float[] cont, float[] tsl, float[] ex, float[] sheet, long gi0, long gj0) {
        int ww = w * w;
        boolean[] in = new boolean[ww];
        float[] dist = new float[ww];
        final float INF = 1e9f;
        for (int k = 0; k < ww; k++) {
            in[k] = cont[k] > 0 && tsl[k] < SHEET_LINE;                 // lakes and fjords too: under the ice
            dist[k] = in[k] ? INF : 0;
        }
        // Distance in from the sheet's edge (sea or warmer land), chamfer; the grid's own edge is no edge.
        float d1 = 1f, d2 = 1.4142f;
        for (int j = 0; j < w; j++)
            for (int i = 0; i < w; i++) {
                int k = j * w + i;
                if (!in[k]) continue;
                float m = dist[k];
                if (i > 0) m = Math.min(m, dist[k - 1] + d1);
                if (j > 0) {
                    m = Math.min(m, dist[k - w] + d1);
                    if (i > 0) m = Math.min(m, dist[k - w - 1] + d2);
                    if (i < w - 1) m = Math.min(m, dist[k - w + 1] + d2);
                }
                dist[k] = m;
            }
        for (int j = w - 1; j >= 0; j--)
            for (int i = w - 1; i >= 0; i--) {
                int k = j * w + i;
                if (!in[k]) continue;
                float m = dist[k];
                if (i < w - 1) m = Math.min(m, dist[k + 1] + d1);
                if (j < w - 1) {
                    m = Math.min(m, dist[k + w] + d1);
                    if (i < w - 1) m = Math.min(m, dist[k + w + 1] + d2);
                    if (i > 0) m = Math.min(m, dist[k + w - 1] + d2);
                }
                dist[k] = m;
            }
        // The dome over the smoothed ground (box mean, SHEET_SMOOTH nodes each way, sea as 0).
        float[] base = new float[ww], tmp = new float[ww];
        for (int k = 0; k < ww; k++) base[k] = cont[k] > 0 ? Math.max(0, h[k]) : 0;
        int r = SHEET_SMOOTH;
        for (int j = 0; j < w; j++)
            for (int i = 0; i < w; i++) {
                float sum = 0; int c = 0;
                for (int q = Math.max(0, i - r); q <= Math.min(w - 1, i + r); q++) { sum += base[j * w + q]; c++; }
                tmp[j * w + i] = sum / c;
            }
        for (int j = 0; j < w; j++)
            for (int i = 0; i < w; i++) {
                float sum = 0; int c = 0;
                for (int q = Math.max(0, j - r); q <= Math.min(w - 1, j + r); q++) { sum += tmp[q * w + i]; c++; }
                base[j * w + i] = sum / c;
            }
        java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
        float[] sd = new float[ww];
        java.util.Arrays.fill(sd, Float.MAX_VALUE);
        for (int k = 0; k < ww; k++) {
            if (!in[k]) continue;
            double cold = Math.min(1, (SHEET_LINE - tsl[k]) / SHEET_RAMP);
            double surf = base[k] + DOME_A * Math.sqrt(Math.min(dist[k], DOME_NODES)) * cold;
            double e = surf - Math.max(0, h[k]);
            if (e > ex[k]) ex[k] = (float) e;
            sheet[k] = 1;
            sd[k] = 0;
            q.add(k);
        }
        // Shelves: over the cold sea next to the sheet, out to a reach that wanders along the front
        // (shelfReach; the user, 2026-12-12: the shelf's edge ran "on a straight line for more than a
        // hundred blocks", seed 2 at -165 -5986 .. -6128: a fixed count of 8-way steps out from the
        // coast drew it straight). Distance in nodes, diagonals sqrt 2.
        float[] reach = new float[ww];
        for (int k = 0; k < ww; k++) reach[k] = cont[k] > 0 ? 0 : (float) shelfReach(seed, gi0 + k % w, gj0 + k / w);
        while (!q.isEmpty()) {
            int k = q.poll(), i = k % w, j = k / w;
            for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                int ii = i + di, jj = j + dj;
                if (ii < 0 || jj < 0 || ii >= w || jj >= w || (di == 0 && dj == 0)) continue;
                int m = jj * w + ii;
                float nd = sd[k] + (di != 0 && dj != 0 ? 1.4142f : 1f);
                if (cont[m] > 0 || tsl[m] >= SHELF_LINE || nd > reach[m] || sd[m] <= nd) continue;
                sd[m] = nd;
                q.add(m);
            }
        }
        for (int m = 0; m < ww; m++) {
            if (cont[m] > 0 || sd[m] == Float.MAX_VALUE || sd[m] == 0) continue;
            double cold = Math.min(1, (SHELF_LINE - tsl[m]) / SHEET_RAMP);
            double e = SHELF_TOP * cold * (1 - 0.5 * sd[m] / reach[m]);
            if (e > ex[m]) ex[m] = (float) e;
            sheet[m] = 1;
        }
    }

    /** The valley glaciers into ex, their moraines into lines; returns the nodes where they begin. */
    private static int[] valleys(long seed, int w, float[] h, float[] cont, float[] bal, float[] tsl, float[] humid, float[] ex,
                                 java.util.List<float[]> lines, long gi0, long gj0, long salt, long ox, long oz) {
        int ww = w * w;
        float[] exIn = ex.clone();                                          // the ice sheets' ice
        FlowField f = FlowRouter.route(w, w, h, salt, null, ox, oz);
        float[] flow = new float[ww], in = new float[ww], trunk = new float[ww];
        int[] order = f.order;
        // How open the ground is (0 in a valley, 1 on a plain): ice leaving its valley spreads to its
        // sides, wider by spread() and thinner, and melts over all that width, so it ends soon (the
        // user, 2026-12-12: "glaciers that reach an open space like a lake should spread around and
        // quickly lose size, this must apply in all scenarios").
        float[] open = new float[ww], open0 = new float[ww];
        for (int k = 0; k < ww; k++) {
            int r = f.receiver[k];
            if (r < 0 || cont[k] <= 0 || h[k] <= 0) continue;
            double rise = walls(w, h, cont, k, r, OPEN_LOOK) - h[k];
            open0[k] = (float) Math.max(0, Math.min(1, 1 - rise / OPEN_RISE));
        }
        for (int j = 0; j < w; j++)
            for (int i = 0; i < w; i++) {
                double s = 0; int c = 0;
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                    int ii = i + di, jj = j + dj;
                    if (ii >= 0 && jj >= 0 && ii < w && jj < w) { s += open0[jj * w + ii]; c++; }
                }
                open[j * w + i] = (float) (s / c);
            }
        for (int q = order.length - 1; q >= 0; q--) {
            int k = order[q];
            double v = Math.max(0, in[k] + (bal[k] < 0 ? bal[k] * spread(open[k]) : bal[k]));
            flow[k] = (float) v;
            int r = f.receiver[k];
            if (r >= 0) in[r] += (float) v;
        }
        for (int k : order) {
            if (flow[k] < ICE_MIN) continue;
            int r = f.receiver[k];
            trunk[k] = Math.max(flow[k], r >= 0 && flow[r] >= ICE_MIN ? trunk[r] : 0);
        }
        boolean[] g = new boolean[ww];
        for (int k = 0; k < ww; k++) g[k] = trunk[k] >= GLACIER_MIN && flow[k] >= ICE_MIN && cont[k] > 0 && h[k] > 0;
        int[] best = new int[ww], snout = new int[ww];
        java.util.Arrays.fill(best, -1);
        for (int k = 0; k < ww; k++) {
            int r = f.receiver[k];
            if (g[k] && r >= 0 && g[r] && (best[r] < 0 || flow[k] > flow[best[r]])) best[r] = k;
        }
        // Along each glacier: how far down to its farthest snout (dist), how far up to its farthest head (up).
        float[] dist = new float[ww], up = new float[ww];
        for (int k : order) {
            if (!g[k]) continue;
            int r = f.receiver[k];
            boolean on = r >= 0 && g[r];
            snout[k] = on ? snout[r] : k;
            dist[k] = on ? dist[r] + (float) step(w, k, r) : 0.5f;
        }
        for (int q = order.length - 1; q >= 0; q--) {
            int k = order[q], r = f.receiver[k];
            if (g[k] && r >= 0 && g[r]) up[r] = Math.max(up[r], up[k] + (float) step(w, k, r));
        }
        // Each glacier's stage and how far it has melted back (stage, by its farthest snout and its biggest flow,
        // the same in every grid that holds it).
        float[] most = new float[ww];
        for (int k = 0; k < ww; k++) if (g[k]) most[snout[k]] = Math.max(most[snout[k]], flow[k]);
        java.util.HashMap<Integer, Double> back = new java.util.HashMap<>();
        java.util.HashMap<Integer, Double> stageOf = new java.util.HashMap<>();
        for (int k = 0; k < ww; k++) {
            if (!g[k] || snout[k] != k) continue;
            double st = stage(tsl[k], h[k], humid[k], most[k]);
            stageOf.put(k, st);
            back.put(k, RETREAT * st * up[k]);
        }
        float[] half = new float[ww], surf = new float[ww];
        boolean[] iced = new boolean[ww], tideOf = new boolean[ww];
        for (int k = 0; k < ww; k++) {
            if (!g[k]) continue;
            int sn = snout[k], r = f.receiver[k], sr = f.receiver[sn];
            double R = back.get(sn), e = dist[k] - R;
            if (e <= 0 || r < 0) continue;
            boolean tide = sr >= 0 && f.isOcean(sr) && R < 0.5;              // still at the sea: a cliff, no thinning
            double taper = tide ? 1 : Math.sqrt(Math.min(1, e / TAPER));
            double sp = spread(open[k]);
            double thick = Math.min(ICE_MAX, ICE_PER * Math.pow(flow[k], 0.35)) * Math.min(1, (flow[k] - ICE_MIN) / ICE_MIN) * taper / Math.sqrt(sp);
            double hf = Math.min(ICE_HALF_MAX, ICE_HALF_PER * Math.pow(flow[k], 0.4)) * (0.6 + 0.4 * taper) * sp;
            double wall = walls(w, h, cont, k, r, (int) Math.ceil(hf) + WALL_LOOK);
            thick = Math.min(thick, Math.max(FLAT_ICE, FIT * (wall - h[k])));
            if (thick < 1) continue;
            iced[k] = true;
            tideOf[k] = tide;
            half[k] = (float) hf;
            surf[k] = (float) (h[k] + thick);
        }
        // Ice only where it runs on unbroken to its glacier's end: a side stream whose ice died out on the way
        // down (too little of it, melting on open ground) left a piece of ice alone on the plain, with no
        // glacier around it (the user, 2026-12-12, seed 6 at 3080 119 and 3336 90: "a glacier completely
        // separate from any other in the middle of a snow plains"). Its end: where the glacier stops, or
        // where it has melted back to.
        boolean[] whole = new boolean[ww];
        for (int k : order) {                                               // downstream first
            if (!iced[k]) continue;
            int r = f.receiver[k];
            if (r >= 0 && iced[r]) { whole[k] = whole[r]; continue; }
            whole[k] = r < 0 || !g[r] || dist[r] <= back.get(snout[r]);
        }
        for (int k = 0; k < ww; k++) if (iced[k] && !whole[k]) iced[k] = false;
        // The surface smooth down the valley (the user, 2026-12-11: "went up 20 blocks out of nowhere
        // while going downhill"): never higher than the main stream's surface just above it, then
        // averaged along the main stem, SURF_PASSES times.
        for (int q = order.length - 1; q >= 0; q--) {
            int k = order[q], r = f.receiver[k];
            if (iced[k] && r >= 0 && iced[r] && best[r] == k && surf[r] > surf[k]) surf[r] = surf[k];
        }
        // A side glacier meets the one it joins at that one's surface, rising from there by JOIN_RISE at most
        // a node up its own stem (not below its own bed): its ice, over the main valley's floor below the
        // junction, kept the side valley's height (the user, 2026-12-14, seed 8317323420296911059 at -13507
        // 182 7099: "why does the glacier ... go so high?": 55 base blocks of ice beside the main glacier's 14).
        boolean[] joinCap = new boolean[ww];
        for (int k : order) {                                               // downstream first
            if (!iced[k]) continue;
            int r = f.receiver[k];
            if (r < 0 || !iced[r] || (best[r] == k && !joinCap[r])) continue;
            double limit = surf[r] + JOIN_RISE * step(w, k, r);
            if (surf[k] <= limit) continue;
            surf[k] = (float) Math.max(h[k] + 1, limit);
            joinCap[k] = true;
        }
        for (int pass = 0; pass < SURF_PASSES; pass++) {
            float[] nx = surf.clone();
            for (int k = 0; k < ww; k++) {
                if (!iced[k]) continue;
                int r = f.receiver[k], u = best[k];
                boolean dn = r >= 0 && iced[r], upOn = u >= 0 && iced[u];
                double sum = 2 * surf[k] + (upOn ? surf[u] : surf[k]) + (dn ? surf[r] : surf[k]);
                nx[k] = (float) Math.max(h[k] + 1, sum / 4);
            }
            surf = nx;
        }
        for (int k = 0; k < ww; k++) {
            if (!iced[k]) continue;
            int r = f.receiver[k], i = k % w, j = k / w;
            double slope = iced[r] ? Math.max(0, surf[k] - surf[r]) / step(w, k, r) : Math.max(0, h[k] - h[r]) / step(w, k, r);
            // Across the valley out to where its walls were looked for: the walls, not the ribbon's own edge, bound the ice
            // (but no further than its own width over lower ground beside it: another valley).
            ribbon(w, h, ex, i, j, r % w - i, r / w - j, slope, Math.ceil(half[k]) + WALL_LOOK, half[k], h[k], surf[k]);
            if (tideOf[k] && f.isOcean(r)) {
                // The front over the sea: a short lobe spreading to its sides (LOBE_SPREAD), its top sinking to the water.
                double thick = surf[k] - h[k], level = 0;
                double dx = r % w - i, dz = r / w - j, l = Math.hypot(dx, dz), len = Math.min(TONGUE_NODES_MAX, TONGUE_PER * thick);
                for (int st = 1; st <= Math.ceil(len); st++)
                    iceStamp(w, h, ex, i + dx / l * st * LOBE_STEP, j + dz / l * st * LOBE_STEP, half[k] * (1 + LOBE_SPREAD * st),
                        level + (surf[k] - level) * (1 - st / (len + 1)), true);
            }
        }
        // Only ice joined to a glacier's middle (or to an ice sheet's): a thin, wide lobe on open ground stood over
        // the bumpy ground only in its hollows, apart from the glacier (the user, 2026-12-12, seed 6 at 3080 119
        // and 3336 90: "a glacier completely separate from any other in the middle of a snow plains").
        {
            boolean[] joined = new boolean[ww];
            java.util.ArrayDeque<Integer> fill = new java.util.ArrayDeque<>();
            for (int k = 0; k < ww; k++)
                if (ex[k] > 0 && (exIn[k] > 0 || iced[k])) { joined[k] = true; fill.add(k); }
            while (!fill.isEmpty()) {
                int k = fill.poll(), i = k % w, j = k / w;
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                    int ii = i + di, jj = j + dj;
                    if (ii < 0 || jj < 0 || ii >= w || jj >= w) continue;
                    int m = jj * w + ii;
                    if (!joined[m] && ex[m] > 0) { joined[m] = true; fill.add(m); }
                }
            }
            for (int k = 0; k < ww; k++) if (ex[k] > 0 && !joined[k]) ex[k] = Math.max(exIn[k], Math.min(ex[k], LONE_ICE));
        }
        // Recessional moraines on each glacier's way back, only within MORAINE_REACH of today's ice (the user,
        // 2026-12-13, seed -8694511424486245155 at 1059 -6738: "what is the moraine ... there is no glacier nearby":
        // an end moraine 16 nodes below the ice). No end moraines where each reached farthest (the user, 2026-12-13:
        // "you can remove end moraines as well").
        for (var en : back.entrySet()) {
            int sn = en.getKey();
            double R = en.getValue(), st = stageOf.get(sn);
            double big = Math.min(1, flow[sn] / 100.0) * 0.5 + 0.5;
            int count = (int) Math.floor(st * 3);
            for (int c = 0; c < count; c++) {
                double u = core.util.Hash.unit(core.util.Hash.of(seed ^ 0x52454345L, gi0 + sn % w, gj0 + sn / w, c));
                double target = R * (c + 0.65 + 0.3 * (u - 0.5)) / (count + 1);
                if (R - target > MORAINE_REACH) continue;
                int p = sn;
                while (best[p] >= 0 && dist[p] < target) p = best[p];
                int pr = f.receiver[p];
                if (pr < 0 || p == sn && dist[p] < target) continue;
                if (f.isOcean(pr)) continue;
                arc(lines, w, gi0, gj0, p, pr, hf(flow[p]) + 0.5, 0.5, REC_W, REC_H * big * (0.6 + 0.4 * u));
            }
            // The ground the ice left as it melted back: moraine (the user, 2026-12-12: "the moraine terrain
            // should expand a bit after the current glacier ends if once in the past the glacier reached that
            // far"), down the old ice's path from today's snout for FORE_NODES at most (no further than the ice
            // once reached), as wide as the ice was there, narrowing towards its end (LINE_FIELD: half width
            // in nodes, then its strength).
            if (R < 0.5) continue;
            int p = sn;
            while (best[p] >= 0 && dist[p] < R) p = best[p];
            double fore = Math.min(R, FORE_NODES);
            double[] last = null;
            for (int st2 = 0; st2 < ww && p >= 0 && g[p]; st2++) {
                double gone = R - dist[p];
                double[] pt = {p % w, p / w, Math.max(0, Math.min(1, 1 - FORE_FADE * gone / fore)), hf(flow[p])};
                if (last != null)
                    lines.add(new float[] {(float) (gi0 + last[0]), (float) (gj0 + last[1]), (float) (gi0 + pt[0]), (float) (gj0 + pt[1]),
                        LINE_FIELD, (float) (0.5 * (last[3] + pt[3])), (float) (0.5 * (last[2] + pt[2]))});
                last = pt;
                if (gone >= fore || p == sn) break;
                int r = f.receiver[p];
                p = r >= 0 && g[r] ? r : -1;
            }
        }
        boolean[] on = new boolean[ww];
        for (int k = 0; k < ww; k++) on[k] = g[k];
        return heads(f, flow, on, w, ICE_MIN, 30.0, ICE_MIN);
    }

    /** Open ground: where the ground within OPEN_LOOK nodes either side rises less than OPEN_RISE base blocks; the ice there up to 1 + OPEN_SPREAD as wide, melting as much faster. */
    static final int OPEN_LOOK = 4;
    /** A side glacier's surface rises at most this many base blocks a node up from the surface of the glacier it joins. */
    static final double JOIN_RISE = 6.0;
    /** Ice apart from any glacier's middle: lowered to this (base blocks under the ground, so the surface stays smooth round it). */
    static final float LONE_ICE = -1f;
    static final double OPEN_RISE = 30.0, OPEN_SPREAD = 2.0;
    private static double spread(double open) { return 1 + OPEN_SPREAD * open * open; }

    private static double hf(double flow) { return Math.min(ICE_HALF_MAX, ICE_HALF_PER * Math.pow(flow, 0.4)); }
    private static double step(int w, int k, int r) { return Math.hypot(k % w - r % w, k / w - r / w); }

    /**
     * A moraine ridge across a valley: an arc through node k (the ice flowing on
     * to r), push nodes downstream of it, len nodes either side, its ends bent
     * back upstream (the shape of the ice's lobe).
     */
    private static void arc(java.util.List<float[]> lines, int w, long gi0, long gj0, int k, int r, double len, double push, double hw, double hgt) {
        if (hgt < 1) return;
        double dx = r % w - k % w, dz = r / w - k / w, l = Math.hypot(dx, dz);
        dx /= l; dz /= l;
        double cx = k % w + dx * push, cz = k / w + dz * push, px = -dz, pz = dx;
        double[] t = {-1, -0.5, 0, 0.5, 1};
        double[][] pt = new double[t.length][];
        for (int a = 0; a < t.length; a++)
            pt[a] = new double[] {cx + px * t[a] * len - dx * t[a] * t[a] * len * 0.6, cz + pz * t[a] * len - dz * t[a] * t[a] * len * 0.6};
        for (int a = 0; a + 1 < t.length; a++)
            lines.add(new float[] {(float) (gi0 + pt[a][0]), (float) (gj0 + pt[a][1]), (float) (gi0 + pt[a + 1][0]), (float) (gj0 + pt[a + 1][1]),
                LINE_RIDGE, (float) hw, (float) hgt});
    }

    /** How high the valley through node k (the ice flowing on to r) is walled in within reach nodes: the lower of the highest ground on its two sides. */
    static double walls(int w, float[] h, float[] cont, int k, int r, int reach) {
        double dx = k % w - r % w, dz = k / w - r / w, l = Math.hypot(dx, dz);
        double px = -dz / l, pz = dx / l, lo = Double.MAX_VALUE;
        for (int side = -1; side <= 1; side += 2) {
            double m = h[k];
            for (int d = 1; d <= reach; d++) {
                int i = (int) Math.round(k % w + side * px * d), j = (int) Math.round(k / w + side * pz * d);
                if (i < 0 || j < 0 || i >= w || j >= w) break;
                int q = j * w + i;
                if (cont[q] > 0 && h[q] > m) m = h[q];
            }
            lo = Math.min(lo, m);
        }
        return lo;
    }

    /** Over the final sea, a glacier's ice at most this many nodes out from its ice on land (ice sheets' shelves as laid). */
    static final int TONGUE_NODES = 2;
    /** Icebergs: up to BERG_NODES out from ice meeting the sea (BERG_SHEET_NODES from a sheet's), as thick as its ice is up to BERG_FULL base blocks. */
    static final int BERG_NODES = 12, BERG_SHEET_NODES = 24;
    static final double BERG_FULL = 15.0;

    /** The line pieces with a point within LINE_KEEP nodes of the region whose node (0, 0) is global (gi0, gj0), n x n (null if none). */
    public static float[] linesNear(float[] l, long gi0, long gj0, int n) {
        if (l == null || l.length == 0) return null;
        final double LINE_KEEP = 8;
        float[] out = new float[l.length];
        int c = 0;
        for (int p = 0; p < l.length; p += LINE_SIZE) {
            boolean in = false;
            for (int e = 0; e < 4 && !in; e += 2)
                in = l[p + e] >= gi0 - LINE_KEEP && l[p + e] <= gi0 + n + LINE_KEEP && l[p + e + 1] >= gj0 - LINE_KEEP && l[p + e + 1] <= gj0 + n + LINE_KEEP;
            if (!in) continue;
            System.arraycopy(l, p, out, c, LINE_SIZE);
            c += LINE_SIZE;
        }
        return c == 0 ? null : java.util.Arrays.copyOf(out, c);
    }

    /**
     * The ice onto the region's own ground. The ice was laid as a thickness over base (base blocks); the region
     * then shaped that ground (shaped, ys x base blocks: mountains scaled, plateaus flattened by a mask, the cap)
     * and dug lake basins into it (h, the final ground). The ice's surface moves by the ground's shift from base to
     * shaped averaged over the ice within CARRY_R nodes (past the region's border too: base, exPad and shaped reach
     * CARRY_R past it, or the two sides of a border took different shifts, a step in the ice), so a surface level across its valley stays level (taken
     * as a thickness over the shaped ground, it leaned as the ground did, 13 blocks across a glacier 160 wide;
     * the user, 2026-12-13, seed -8694511424486245155 at -743 12947: "a glacier's side to side height change is
     * too clearly slanted"), and not at all by the basins (it sank with a lake's floor and the water covered it,
     * cutting the glacier in two; the user, 2026-12-12, seed 6 at 3227 -49: "a lake deleted a section of a glacier").
     */
    static final int CARRY_R = 6;

    private static void carry(float[] out, float[] ex0, float[] h, float[] base, float[] exPad, float[] shaped, double ys, int n) {
        final int P = CARRY_R, m = n + 2 * P, mm = m * m, W = 2 * P + 1;
        float[] sum = new float[mm], cnt = new float[mm], tmp = new float[mm], tc = new float[mm];
        for (int q = 0; q < mm; q++)
            if (exPad[q] > 0 && !Float.isNaN(base[q]) && !Float.isNaN(shaped[q])) { sum[q] = (float) (shaped[q] / ys - base[q]); cnt[q] = 1; }
        // Box sums of the ice's shifts, W wide (rows, then columns), centred.
        for (int j = 0; j < m; j++) {
            float s = 0, c = 0;
            for (int i = 0; i < m + P; i++) {
                if (i < m) { s += sum[j * m + i]; c += cnt[j * m + i]; }
                if (i - W >= 0) { s -= sum[j * m + i - W]; c -= cnt[j * m + i - W]; }
                if (i - P >= 0 && i - P < m) { tmp[j * m + i - P] = s; tc[j * m + i - P] = c; }
            }
        }
        for (int i = 0; i < m; i++) {
            float s = 0, c = 0;
            for (int j = 0; j < m + P; j++) {
                if (j < m) { s += tmp[j * m + i]; c += tc[j * m + i]; }
                if (j - W >= 0) { s -= tmp[(j - W) * m + i]; c -= tc[(j - W) * m + i]; }
                if (j - P >= 0 && j - P < m) { sum[(j - P) * m + i] = s; cnt[(j - P) * m + i] = c; }
            }
        }
        for (int j = 0; j < n; j++)
            for (int i = 0; i < n; i++) {
                int k = j * n + i, q = (j + P) * m + i + P;
                if (ex0[k] <= NO_ICE || base[q] <= 0 || h[k] <= 0) continue;   // the sea's ice stays as laid (finish)
                double sh = cnt[q] > 0.5f ? sum[q] / cnt[q] : shaped[q] / ys - base[q];
                out[k] = (float) Math.max(NO_ICE, base[q] + ex0[k] + sh - h[k] / ys);
            }
    }
    /**
     * Valley ice begins below the summits, never on them: its surface at most SUMMIT_CLEAR under the highest final
     * ground within SUMMIT_R nodes (the user, 2026-12-20, seed 916877271519338889 at 3601 310 -11296: "there is a
     * glacier right at the top of a mountain, it should only have started lower down (unless it is a continental
     * glacier)"). Against the final ground (the neighbours' past the border, shaped), as the ice is laid; the ice
     * sheets' ice stays.
     */
    private static void clearSummits(float[] out, float[] sheet, float[] h, float[] shaped, double ys, int n) {
        final int P = CARRY_R, m = n + 2 * P, R = SUMMIT_R;
        float[] g = new float[m * m], row = new float[m * m];
        for (int j = 0; j < m; j++)
            for (int i = 0; i < m; i++) {
                int ri = i - P, rj = j - P;
                float v;
                if (ri >= 0 && rj >= 0 && ri < n && rj < n) v = (float) (h[rj * n + ri] / ys);
                else v = shaped == null || Float.isNaN(shaped[j * m + i]) ? -Float.MAX_VALUE : (float) (shaped[j * m + i] / ys);
                g[j * m + i] = v;
            }
        for (int j = 0; j < m; j++)
            for (int i = 0; i < m; i++) {
                float mx = -Float.MAX_VALUE;
                for (int ii = Math.max(0, i - R); ii <= Math.min(m - 1, i + R); ii++) mx = Math.max(mx, g[j * m + ii]);
                row[j * m + i] = mx;
            }
        for (int j = 0; j < n; j++)
            for (int i = 0; i < n; i++) {
                int k = j * n + i;
                if (out[k] <= 0 || h[k] <= 0 || (sheet != null && sheet[k] > 0)) continue;
                float mx = -Float.MAX_VALUE;
                for (int jj = j + P - R; jj <= j + P + R; jj++) mx = Math.max(mx, row[jj * m + i + P]);
                double cap = mx - SUMMIT_CLEAR - h[k] / ys;
                if (out[k] > cap) out[k] = (float) Math.max(NO_ICE + 1, cap);
            }
    }

    /** finish: today's ice against the final coast, and its icebergs. */
    public record Final(float[] ex, float[] berg) {}

    /**
     * today's ice against the region's final ground h (n x n, sea at or below
     * 0): over the sea only a glacier's cliff, at most TONGUE_NODES out from its
     * ice on land, its top sinking to the water (the ground the ice was laid on
     * is older than the final coast: a glacier flowing over land that became a
     * fjord iced the whole fjord), and the ice sheets' shelves. Where ice meets
     * open sea it breaks into icebergs (the user, 2026-12-11), out to BERG_NODES.
     */
    public static Final finish(float[] ex0, float[] sheet, float[] h, float[] base, float[] exPad, float[] shaped, double ys, float[] cont, int n) {
        if (ex0 == null) return new Final(null, null);
        int nn = n * n;
        boolean[] sea = seaOf(h, cont, n);
        float[] out = ex0.clone();
        if (base != null && exPad != null && shaped != null) carry(out, ex0, h, base, exPad, shaped, ys, n);
        clearSummits(out, sheet, h, shaped, ys, n);
        int[] dist = new int[nn];
        java.util.Arrays.fill(dist, Integer.MAX_VALUE);
        java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
        float[] src = new float[nn];
        for (int k = 0; k < nn; k++) if (!sea[k] && ex0[k] > 0) { dist[k] = 0; src[k] = ex0[k] + h[k]; q.add(k); }
        while (!q.isEmpty()) {
            int k = q.poll(), i = k % n, j = k / n;
            if (dist[k] >= TONGUE_NODES) continue;
            for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                int ii = i + di, jj = j + dj;
                if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                int m = jj * n + ii;
                if (!sea[m] || dist[m] <= dist[k] + 1) continue;
                dist[m] = dist[k] + 1; src[m] = src[k]; q.add(m);
            }
        }
        for (int k = 0; k < nn; k++) {
            if (!sea[k] || (sheet != null && sheet[k] > 0)) continue;
            if (dist[k] > TONGUE_NODES) { out[k] = Math.min(out[k], NO_ICE); continue; }
            out[k] = (float) Math.min(out[k], src[k] * (1 - dist[k] / (TONGUE_NODES + 1.0)));
        }
        // Icebergs: out over the open sea from ice that meets it.
        float[] berg = new float[nn];
        int[] bd = new int[nn], reach = new int[nn];
        java.util.Arrays.fill(bd, Integer.MAX_VALUE);
        boolean anyBerg = false;
        for (int k = 0; k < nn; k++) {
            if (out[k] <= 0) continue;
            int i = k % n, j = k / n;
            boolean open = false;
            for (int dj = -1; dj <= 1 && !open; dj++) for (int di = -1; di <= 1; di++) {
                int ii = i + di, jj = j + dj;
                if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                int m = jj * n + ii;
                if (sea[m] && out[m] <= 0) { open = true; break; }
            }
            if (!open) continue;
            float st = (float) Math.min(1, (out[k] + Math.max(0, h[k])) / BERG_FULL);
            if (st <= berg[k]) continue;
            berg[k] = st; bd[k] = 0; reach[k] = sheet != null && sheet[k] > 0 || sea[k] ? BERG_SHEET_NODES : BERG_NODES;
            q.add(k);
            anyBerg = true;
        }
        if (!anyBerg) return new Final(out, null);
        float[] str = berg.clone();
        while (!q.isEmpty()) {
            int k = q.poll(), i = k % n, j = k / n;
            if (bd[k] >= reach[k]) continue;
            for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                int ii = i + di, jj = j + dj;
                if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                int m = jj * n + ii;
                if (!sea[m] || out[m] > 0 || bd[m] <= bd[k] + 1) continue;
                bd[m] = bd[k] + 1; str[m] = str[k]; reach[m] = reach[k]; q.add(m);
            }
        }
        for (int k = 0; k < nn; k++) {
            if (!sea[k] || out[k] > 0 || bd[k] == Integer.MAX_VALUE || bd[k] == 0) { berg[k] = 0; continue; }
            berg[k] = (float) (str[k] * (1 - bd[k] / (reach[k] + 1.0)));
        }
        return new Final(out, berg);
    }
    /**
     * The sea on an n x n grid: open sea (cont <= 0, at or below its level) and
     * whatever at or below its level joins it (fjords), not the beds of lakes.
     */
    static boolean[] seaOf(float[] h, float[] cont, int n) {
        boolean[] sea = new boolean[n * n];
        java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
        for (int k = 0; k < n * n; k++) if (h[k] <= 0 && cont[k] <= 0) { sea[k] = true; q.add(k); }
        while (!q.isEmpty()) {
            int k = q.poll(), i = k % n, j = k / n;
            for (int d = 0; d < 4; d++) {
                int ii = i + (d == 0 ? 1 : d == 1 ? -1 : 0), jj = j + (d == 2 ? 1 : d == 3 ? -1 : 0);
                if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                int m = jj * n + ii;
                if (sea[m] || h[m] > 0) continue;
                sea[m] = true;
                q.add(m);
            }
        }
        return sea;
    }
    /** Along the flow a node's piece of ribbon reaches this far (nodes; its neighbours' pieces take over beyond). */
    static final double RIBBON_ALONG = 0.8;
    /** Ground this far (base blocks) under a piece's own floor is another valley: there the piece keeps to its own width. */
    static final double SPILL = 4.0;
    /**
     * Past its own width, out to the valley's walls, a glacier's surface falls SIDE_DROP base blocks a node:
     * level out to the walls, it ran up side hollows almost to the passes above them (the user, 2026-12-12,
     * seed 5 at -13868 -14622: "it should have gone about 5-10 blocks lower in that spot").
     */
    static final double SIDE_DROP = 2.5;
    /** Passes of averaging the glaciers' surface along the stream. */
    static final int SURF_PASSES = 6;

    /**
     * One node's piece of a valley glacier: across the flow (dx, dz) its
     * surface surf (base blocks) within half nodes, falling ICE_EDGE x d^2
     * beyond; along it, only RIBBON_ALONG nodes, falling slope a node
     * downstream (a round piece spread each node's surface down the valley over
     * the lower ground: ice standing far over its valley, the user, 2026-12-11).
     * Not over the sea.
     */
    private static void ribbon(int w, float[] h, float[] ex, double ci, double cj, double dx, double dz, double slope, double wide, double narrow,
                               double floor, double surf) {
        double l = Math.hypot(dx, dz);
        dx /= l; dz /= l;
        double reach = wide + 3;
        for (int j = Math.max(0, (int) Math.floor(cj - reach)); j <= Math.min(w - 1, (int) Math.ceil(cj + reach)); j++)
            for (int i = Math.max(0, (int) Math.floor(ci - reach)); i <= Math.min(w - 1, (int) Math.ceil(ci + reach)); i++) {
                double ox = i - ci, oz = j - cj, a = ox * dx + oz * dz, c = Math.abs(-ox * dz + oz * dx);
                if (Math.abs(a) > RIBBON_ALONG || c > reach) continue;
                int m = j * w + i;
                if (h[m] <= 0) continue;
                boolean lower = h[m] < floor - slope * Math.max(0, a) - SPILL;
                double half = lower ? narrow : wide;
                double sf = surf - slope * a - (c <= half ? 0 : ICE_EDGE * (c - half) * (c - half)) - SIDE_DROP * Math.max(0, Math.min(c, half) - narrow);
                // Over another, lower valley no thicker than the piece's own ice: a side glacier's piece over
                // the main valley's floor stood at the side valley's height, 55 base blocks over that floor
                // (the user, 2026-12-14, seed 8317323420296911059 at -13507 182 7099: "why does the glacier ...
                // go so high?").
                if (lower) sf = Math.min(sf, h[m] + (surf - floor));
                double e = sf - h[m];
                if (e > ex[m]) ex[m] = (float) Math.max(NO_ICE, e);
            }
    }

    /** One node's ribbon of ice: surface surf (base blocks) within half nodes of (ci, cj), falling ICE_EDGE x d^2 beyond; over the sea only if overSea (the tongue). */
    private static void iceStamp(int w, float[] h, float[] ex, double ci, double cj, double half, double surf, boolean overSea) {
        double reach = half + 3;
        for (int j = Math.max(0, (int) Math.floor(cj - reach)); j <= Math.min(w - 1, (int) Math.ceil(cj + reach)); j++)
            for (int i = Math.max(0, (int) Math.floor(ci - reach)); i <= Math.min(w - 1, (int) Math.ceil(ci + reach)); i++) {
                double d = Math.hypot(i - ci, j - cj);
                if (d > reach) continue;
                double sf = surf - (d <= half ? 0 : ICE_EDGE * (d - half) * (d - half));
                int m = j * w + i;
                if (!overSea && h[m] <= 0) continue;              // over the sea only the tongue (a glacier along a fjord's shore iced the whole fjord over)
                double e = sf - Math.max(0, h[m]);
                if (e > ex[m]) ex[m] = (float) Math.max(NO_ICE, e);
            }
    }

    /**
     * How high a trough through node k (the ice flowing on to r) is walled in:
     * the highest land within CONFINE_R nodes to its left and to its right,
     * the lower of the two. A fjord runs between mountains on both sides (one
     * range beside a low coast gave wide bays).
     */
    static double confined(int w, float[] h, float[] cont, int k, int r) {
        double dx = k % w - r % w, dz = k / w - r / w, l = Math.hypot(dx, dz);
        double px = -dz / l, pz = dx / l, lo = Double.MAX_VALUE;
        for (int side = -1; side <= 1; side += 2) {
            double m = 0;
            for (int d = 1; d <= CONFINE_R; d++) {
                int i = (int) Math.round(k % w + side * px * d), j = (int) Math.round(k / w + side * pz * d);
                if (i < 0 || j < 0 || i >= w || j >= w) break;
                int q = j * w + i;
                if (cont[q] > 0 && h[q] > m) m = h[q];
            }
            lo = Math.min(lo, m);
        }
        return lo;
    }

    /**
     * A fjord is one sea from its mouth to its head (the user, 2026-12-12: "make
     * sure when making fjord that the ocean inside it will be entirely
     * connected"). Its channel is a node or two wide, and the smooth ground
     * through the nodes (the B-spline) lifted a shallow stretch of it, most
     * where it stepped diagonally, to the sea's level: dry land across the
     * fjord, splitting its sea in two (seed 3 at 8990 5938). So the smooth
     * ground at each fjord node and half way to the next stays FJORD_OPEN
     * below the sea, the nodes under it lowered as much as it takes.
     */
    static final double FJORD_OPEN = 3.0;
    static final int OPEN_PASSES = 6;

    private static void openFjords(int w, float[] h, float[] cont, boolean[] fixed, FlowField f, float[] below) {
        for (int pass = 0; pass < OPEN_PASSES; pass++) {
            boolean changed = false;
            for (int k = 0; k < h.length; k++) {
                if (below[k] <= 0) continue;
                int r = f.receiver[k];
                if (r < 0) continue;
                int ki = k % w, kj = k / w;
                changed |= openAt(w, h, cont, fixed, ki, kj);
                changed |= openAt(w, h, cont, fixed, ki + 0.5 * (r % w - ki), kj + 0.5 * (r / w - kj));
            }
            if (!changed) break;
        }
    }

    /** Lowers the nodes nearest (u, v) so the B-spline there is FJORD_OPEN below the sea; true if it did. */
    private static boolean openAt(int w, float[] h, float[] cont, boolean[] fixed, double u, double v) {
        int i = (int) Math.floor(u), j = (int) Math.floor(v);
        if (i < 1 || j < 1 || i + 2 >= w || j + 2 >= w) return false;
        double[] wx = bsplineW(u - i), wz = bsplineW(v - j);
        double val = 0, wsum = 0;
        for (int b = 0; b < 4; b++)
            for (int c = 0; c < 4; c++) {
                int m = (j - 1 + b) * w + i - 1 + c;
                double wt = wx[c] * wz[b];
                val += wt * h[m];
                if (b >= 1 && b <= 2 && c >= 1 && c <= 2 && wt > 0.15 && cont[m] > 0 && (fixed == null || !fixed[m])) wsum += wt;
            }
        double e = val + FJORD_OPEN;
        if (e <= 1e-3 || wsum <= 0) return false;
        for (int b = 1; b <= 2; b++)
            for (int c = 1; c <= 2; c++) {
                int m = (j - 1 + b) * w + i - 1 + c;
                if (wx[c] * wz[b] > 0.15 && cont[m] > 0 && (fixed == null || !fixed[m])) h[m] -= (float) (e / wsum);
            }
        return true;
    }

    private static double[] bsplineW(double t) {
        double t2 = t * t, t3 = t2 * t;
        return new double[] {(1 - t) * (1 - t) * (1 - t) / 6, (3 * t3 - 6 * t2 + 4) / 6, (-3 * t3 + 3 * t2 + 3 * t + 1) / 6, t3 / 6};
    }

    /** The highest land within r nodes (a square) of each node. */
    static float[] maxAround(int w, float[] h, float[] cont, int r) {
        float[] a = new float[w * w], b = new float[w * w];
        for (int j = 0; j < w; j++)
            for (int i = 0; i < w; i++) {
                float m = -Float.MAX_VALUE;
                for (int q = Math.max(0, i - r); q <= Math.min(w - 1, i + r); q++) if (cont[j * w + q] > 0 && h[j * w + q] > m) m = h[j * w + q];
                a[j * w + i] = m;
            }
        for (int j = 0; j < w; j++)
            for (int i = 0; i < w; i++) {
                float m = -Float.MAX_VALUE;
                for (int q = Math.max(0, j - r); q <= Math.min(w - 1, j + r); q++) if (a[q * w + i] > m) m = a[q * w + i];
                b[j * w + i] = m;
            }
        return b;
    }

    /**
     * Lowers out to the trough round node (ci, cj): floor within floorHalf
     * nodes, walls rising WALL_STEEP x d^2 beyond, out to reach; never above
     * the ground as it was (h0). bowl: a cirque instead, its floor rising
     * as a bowl from the middle to the rim at reach (= floorHalf).
     */
    private static void stamp(int w, float[] h0, float[] out, float[] cont, boolean[] fixed, int ci, int cj,
                              double floorHalf, double reach, double floor, double steep, double maxCut, boolean bowl) {
        int r = (int) Math.ceil(reach);
        for (int j = Math.max(0, cj - r); j <= Math.min(w - 1, cj + r); j++)
            for (int i = Math.max(0, ci - r); i <= Math.min(w - 1, ci + r); i++) {
                int m = j * w + i;
                if (cont[m] <= 0 || h0[m] <= 0 || (fixed != null && fixed[m])) continue;
                double d = Math.hypot(i - ci, j - cj);
                if (d > reach) continue;
                double p;
                if (bowl) {
                    double u = d / reach;
                    p = floor + (h0[m] - floor) * u * u;             // a bowl, meeting the old ground at its rim
                } else p = d <= floorHalf ? floor : floor + steep * (d - floorHalf) * (d - floorHalf);
                p = Math.max(p, h0[m] - maxCut);                     // no deeper than the glacier cut at its own node (a low node's floor flattened the hills beside it)
                if (p < out[m]) out[m] = (float) p;
            }
    }
}
