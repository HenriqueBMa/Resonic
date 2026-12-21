package core.terrain;

import core.rivers.ColumnPatch;

/**
 * Today's glaciers and ice sheets (Glaciers.today) laid into the chunks.
 * Region.iceEx says per node how far the ice's surface stands over the
 * ground; here it is bilinear between the nodes, ice where it is MIN_ICE
 * over the column's ground (over a river's water: the river runs on under
 * the ice and comes out at its end, the meltwater stream).
 *
 * Moraines, the gravel and stone the ice pushed and carried (the ground is
 * raised, ColumnPatch.groundY, and marked, ColumnPatch.moraine, for the mod's
 * stones; never on water or banks, so the streams cut through):
 *  - lateral: just outside the ice, where it melts (below today's snowline), a
 *    ridge MORAINE_H blocks high at most;
 *  - end and recessional: ridges across the valley where a glacier reached
 *    farthest and where it stood still melting back (Region.iceLines);
 *  - the ground below the snout that the ice left melting back: gravel and
 *    stones in low hummocks (Region.iceLines, LINE_FIELD).
 *
 * Icebergs (Region.iceBerg): off ice that meets the open sea, blocks of ice
 * BERG_CELL apart at most, fewer and smaller further out, a few blocks over
 * the water and more under it.
 *
 * No ice nor moraine where an active volcano warms the ground (the user,
 * 2026-12-11: a glacier on top of an active volcano).
 */
public final class GlacierIce {
    private GlacierIce() {}

    /** Ice at most this thick (blocks; ice sheets); thinner than MIN_ICE is none. */
    static final double MAX_THICK = 100.0, MIN_ICE = 3.0;
    /** A glacier lying on a lake stands at most this far over its water (blocks). */
    static final double LAKE_ICE = 6.0;
    /** Lateral moraines: a ridge across the MORAINE_W blocks just under the ice's surface outside it, MORAINE_H high at most, where the ice melts. */
    static final double MORAINE_W = 10.0, MORAINE_H = 5.0;
    /** ... only by ice at least MORAINE_ICE thick within a node (not every thin edge). */
    static final double MORAINE_ICE = 8.0;
    /** The ground a glacier left melting back (Glaciers.LINE_FIELD): gravel and stones in hummocks up to FIELD_H blocks, about FIELD_WAVE blocks apart. */
    static final double FIELD_H = 1.4, FIELD_WAVE = 9.0;
    /** The hummocks stand only where their noise tops this (rescaled, so as high as before): about 7.6 % of the ground, a third of the 22.9 % with none (the user, 2026-12-15: "make floor bumps in glaciers 3x rarer but with the same height"). */
    static final double FIELD_SPARSE = 0.31;   // FIELD_H 2.5 until the user, 2026-12-15: "bumps up to 2 blocks tall, only make them up to 1 block tall" (rounded: 1.4 is 1 at most)
    /**
     * The lateral moraines on past today's ice (beside the moraine ground): a ridge SIDE_HALF blocks either
     * side of a line SIDE_OUT blocks outside the old glacier's flow width (not the ground's, which narrows to its end;
     * the ice itself spread wider than its flow width)
     * (the user, 2026-12-15: they "drop ... immediately when it ends" and "became narrower, ... it should reach
     * sideways to -13328 128 7520").
     * A bell (cosine) across it, SIDE_HALF 12 (was a parabola 8 blocks either side, sides of up to 1.25
     * blocks a block, its foot a kink: the user, 2026-12-18, "the lateral moraines on glaciers that have
     * eroded is too sharp (almost 90 degree angle)"): now at most 0.65 a block, about 33 degrees, the
     * slope of loose moraine, and none at its foot or crest.
     */
    static final double SIDE_HALF = 12.0, SIDE_OUT = 6.0;
    /**
     * Rivers and lakes cut through moraines (the user, 2026-12-18: "rivers are cutting straight through them
     * without carving or going on top of them"): ridges and hummocks come down to nothing at the water over
     * WATER_NOTCH blocks (ColumnPatch.waterDist), a notch as gentle as their sides, instead of walls at its edge.
     */
    static final double WATER_NOTCH = 8.0;
    /** How big (blocks) the patches at the moraine ground's ragged end are (Glaciers.FORE_RAGGED). */
    static final double FIELD_RAG = 14.0;
    /** Over the sea the ice reaches down into the water, its thickness over the water up to this far. */
    public static final int SUBMERGED = 8;
    /** Icebergs: one per BERG_CELL x BERG_CELL blocks at most (BERG_CHANCE where they lie thickest), BERG_R blocks across at most, up to BERG_H over the water. */
    static final int BERG_CELL = 14;
    static final double BERG_CHANCE = 0.55, BERG_R = 6.0, BERG_H = 7.0;

    /** Node grid round a chunk: the ice's surface over the ground (ex), the thickest ice within a node, the snowline margin, icebergs, W x W nodes from global node (gi0, gj0). */
    static final class Field {
        final long gi0, gj0;
        final int w;
        final float[] ex, near, margin, berg, surf;
        boolean any;
        Field(long gi0, long gj0, int w) { this.gi0 = gi0; this.gj0 = gj0; this.w = w; ex = new float[w * w]; near = new float[w * w]; margin = new float[w * w]; berg = new float[w * w]; surf = new float[w * w]; }
    }

    /** World x of the centre of global node gi. */
    static double nodeX(WorldSettings s, long gi) { return Region.originOfX(0, s) + (gi + 0.5) * s.cellSize(); }
    static double nodeZ(WorldSettings s, long gj) { return Region.originOfZ(0, s) + (gj + 0.5) * s.cellSize(); }
    /** Global node whose cell holds world x. */
    static long nodeOfX(WorldSettings s, double x) { return (long) Math.floor((x - Region.originOfX(0, s)) / s.cellSize()); }
    static long nodeOfZ(WorldSettings s, double z) { return (long) Math.floor((z - Region.originOfZ(0, s)) / s.cellSize()); }
    /** World x in global node coordinates (node gi's centre at gi). */
    static double gx(WorldSettings s, double x) { return (x - Region.originOfX(0, s)) / s.cellSize() - 0.5; }
    static double gz(WorldSettings s, double z) { return (z - Region.originOfZ(0, s)) / s.cellSize() - 0.5; }

    static Field field(WorldModel m, long gi0, long gj0, int w) {
        WorldSettings s = m.settings;
        int P = w + 2;                                                  // a node more each side, for near
        float[] ex = new float[P * P], h = new float[P * P], tmp = new float[P * P], berg = new float[P * P];
        boolean any = false;
        for (int j = 0; j < P; j++)
            for (int i = 0; i < P; i++) {
                long gi = gi0 - 1 + i, gj = gj0 - 1 + j;
                double x = nodeX(s, gi), z = nodeZ(s, gj);
                Region r = m.regionAt(x, z);
                int u = (int) Math.round(r.toU(x)), v = (int) Math.round(r.toV(z));
                u = Math.max(0, Math.min(r.n - 1, u)); v = Math.max(0, Math.min(r.n - 1, v));
                int q = j * P + i;
                ex[q] = r.iceEx == null ? Glaciers.NO_ICE : r.iceEx[v * r.n + u];
                berg[q] = r.iceBerg == null ? 0 : r.iceBerg[v * r.n + u];
                h[q] = r.height[v * r.n + u];
                tmp[q] = (float) r.temperature(u, v);
                if (ex[q] > -MORAINE_W || berg[q] > 0) any = true;
            }
        Field f = new Field(gi0, gj0, w);
        if (!any) return f;
        f.any = true;
        for (int j = 0; j < w; j++)
            for (int i = 0; i < w; i++) {
                int q = (j + 1) * P + i + 1, k = j * w + i;
                f.ex[k] = ex[q];
                // Past the ice's edge its surface runs on (EDGE_DROP lower), so the ground, not the curve, ends it.
                double sv;
                if (ex[q] >= 0) sv = Math.max(0, h[q]) + ex[q];
                else {
                    sv = Math.max(0, h[q]) + Math.max(ex[q], -EX_FLOOR);
                    for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                        int o = q + dj * P + di;
                        if (ex[o] >= 0 && h[q] >= h[o] - Glaciers.SPILL) sv = Math.max(sv, Math.max(0, h[o]) + ex[o] - EDGE_DROP);   // not out over lower ground
                    }
                }
                f.surf[k] = (float) (sv / s.yScale);
                f.berg[k] = berg[q];
                float mx = 0;
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) mx = Math.max(mx, ex[q + dj * P + di]);
                f.near[k] = mx / (float) s.yScale;
                f.margin[k] = (float) Glaciers.todayMargin(tmp[q], h[q] / s.yScale);
            }
        return f;
    }

    /** Bilinear of a node array at world (x, z) (node centres at whole node coordinates + 0.5). */
    static double sample(WorldSettings s, Field f, float[] a, double x, double z) {
        double u = gx(s, x) - f.gi0, v = gz(s, z) - f.gj0;
        int i = (int) Math.floor(u), j = (int) Math.floor(v);
        double fx = u - i, fz = v - j;
        i = Math.max(0, Math.min(f.w - 2, i)); j = Math.max(0, Math.min(f.w - 2, j));
        return (a[j * f.w + i] * (1 - fx) + a[j * f.w + i + 1] * fx) * (1 - fz) + (a[(j + 1) * f.w + i] * (1 - fx) + a[(j + 1) * f.w + i + 1] * fx) * fz;
    }

    /** Nodes' ice under the ground count as at most this far under it (base blocks) in the smooth surface (NO_ICE would drag the edges down). */
    static final double EX_FLOOR = 20.0;
    /** ... and next to a node with ice, its surface EDGE_DROP lower (base blocks). */
    static final double EDGE_DROP = 3.0;

    /** Cubic B-spline of a node array at world (x, z): smooth across the nodes' borders (needs 2 nodes to spare round it). */
    static double smooth(WorldSettings s, Field f, float[] a, double x, double z) {
        double u = gx(s, x) - f.gi0, v = gz(s, z) - f.gj0;
        int i = (int) Math.floor(u), j = (int) Math.floor(v);
        double fx = u - i, fz = v - j;
        double[] wx = bspline(fx), wz = bspline(fz);
        double sum = 0;
        for (int b = 0; b < 4; b++) {
            int jj = Math.max(0, Math.min(f.w - 1, j - 1 + b));
            double row = 0;
            for (int c = 0; c < 4; c++) row += wx[c] * a[jj * f.w + Math.max(0, Math.min(f.w - 1, i - 1 + c))];
            sum += wz[b] * row;
        }
        return sum;
    }

    private static double[] bspline(double t) {
        double t2 = t * t, t3 = t2 * t;
        return new double[] {(1 - t) * (1 - t) * (1 - t) / 6, (3 * t3 - 6 * t2 + 4) / 6, (-3 * t3 + 3 * t2 + 3 * t + 1) / 6, t3 / 6};
    }

    /** The nodes round chunk p, with a node to spare each side for the bilinear and the icebergs reaching in. */
    static Field fieldFor(WorldModel m, ColumnPatch p) {
        WorldSettings s = m.settings;
        long gi0 = nodeOfX(s, p.x0 - BERG_CELL - 0.5) - 2, gj0 = nodeOfZ(s, p.z0 - BERG_CELL - 0.5) - 2;
        long gi1 = nodeOfX(s, p.x0 + p.w + BERG_CELL + 0.5) + 2;
        return field(m, gi0, gj0, (int) (gi1 - gi0 + 2));
    }

    /** The moraine lines of the regions round chunk p that come near it (in blocks: x0, z0, x1, z1, kind, half width, height). */
    static double[] linesFor(WorldModel m, ColumnPatch p) {
        WorldSettings s = m.settings;
        java.util.LinkedHashSet<Region> regs = new java.util.LinkedHashSet<>();
        for (int c = 0; c < 4; c++) regs.add(m.regionAt(p.x0 + (c & 1) * (p.w - 1), p.z0 + (c >> 1) * (p.h - 1)));
        double cell = s.cellSize(), ox = Region.originOfX(0, s), oz = Region.originOfZ(0, s);
        double pad = Glaciers.REC_W + 1;
        java.util.ArrayList<double[]> out = new java.util.ArrayList<>();
        for (Region r : regs) {
            if (r.iceLines == null) continue;
            float[] l = r.iceLines;
            for (int q = 0; q < l.length; q += Glaciers.LINE_SIZE) {
                double x0 = ox + (l[q] + 0.5) * cell, z0 = oz + (l[q + 1] + 0.5) * cell, x1 = ox + (l[q + 2] + 0.5) * cell, z1 = oz + (l[q + 3] + 0.5) * cell;
                double hw = l[q + 4] == Glaciers.LINE_FIELD ? l[q + 5] * cell : l[q + 5], pd = Math.max(pad, hw + SIDE_OUT + SIDE_HALF + 1);
                if (Math.max(x0, x1) < p.x0 - pd || Math.min(x0, x1) > p.x0 + p.w + pd || Math.max(z0, z1) < p.z0 - pd || Math.min(z0, z1) > p.z0 + p.h + pd) continue;
                out.add(new double[] {x0, z0, x1, z1, l[q + 4], hw, l[q + 6]});
            }
        }
        double[] a = new double[out.size() * 7];
        for (int q = 0; q < out.size(); q++) System.arraycopy(out.get(q), 0, a, q * 7, 7);
        return a;
    }

    /**
     * Whether moraine-ground piece q (in lines, as linesFor) goes on into another at its end (atEnd) or start:
     * round such a joint the side ridges go on (the outside of a bend in the old path fell past both pieces' ends
     * and was left without; the user, 2026-12-15 at -13343 142 7499), round the path's own ends not.
     */
    static boolean joined(double[] lines, int q, boolean atEnd) {
        double x = lines[q + (atEnd ? 2 : 0)], z = lines[q + (atEnd ? 3 : 1)];
        for (int o = 0; o < lines.length; o += 7) {
            if (o == q || lines[o + 4] != Glaciers.LINE_FIELD) continue;
            if (Math.abs(lines[o + (atEnd ? 0 : 2)] - x) < 0.01 && Math.abs(lines[o + (atEnd ? 1 : 3)] - z) < 0.01) return true;
        }
        return false;
    }

    /** Where along segment (x0, z0)-(x1, z1) the point (x, z) lies (0 .. 1 over it). */
    static double segT(double x, double z, double x0, double z0, double x1, double z1) {
        double dx = x1 - x0, dz = z1 - z0, l2 = dx * dx + dz * dz;
        return l2 == 0 ? 0.5 : ((x - x0) * dx + (z - z0) * dz) / l2;
    }

    /** Distance from (x, z) to segment (x0, z0)-(x1, z1). */
    static double segDist(double x, double z, double x0, double z0, double x1, double z1) {
        double dx = x1 - x0, dz = z1 - z0, l2 = dx * dx + dz * dz;
        double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((x - x0) * dx + (z - z0) * dz) / l2));
        return Math.hypot(x - x0 - t * dx, z - z0 - t * dz);
    }

    /** Lays today's ice into chunk p: ColumnPatch.iceTopY and iceDebris, the moraines (groundY raised, ColumnPatch.moraine), the icebergs. */
    public static void apply(WorldModel m, ColumnPatch p) {
        WorldSettings s = m.settings;
        Field f = fieldFor(m, p);
        double[] lines = linesFor(m, p);
        if (!f.any && lines.length == 0) return;
        int sea = s.seaLevel - 1;
        for (int k = 0; k < p.w * p.h; k++) {
            int bx = p.x0 + (k % p.w), bz = p.z0 + (k / p.w);
            double x = bx + 0.5, z = bz + 0.5;
            boolean ocean = (p.flags[k] & ColumnPatch.OCEAN) != 0;
            boolean wet = ocean || p.hasWater(k) || (p.flags[k] & (ColumnPatch.LAKE | ColumnPatch.RIVER | ColumnPatch.POND)) != 0;
            // Moraine ridges and moraine ground near the column.
            double ridge = 0, field = 0, sideRidge = 0, inside = 0;
            for (int q = 0; q < lines.length; q += 7) {
                double d = segDist(x, z, lines[q], lines[q + 1], lines[q + 2], lines[q + 3]), hw = lines[q + 5];
                boolean fieldLine = lines[q + 4] == Glaciers.LINE_FIELD;
                if (d >= hw + (fieldLine ? SIDE_OUT + SIDE_HALF : 0)) continue;
                if (fieldLine) {
                    // Its last FORE_RAGGED share in patches (along: 0 at today's snout, 1 at its end), not a straight cut.
                    double along = (1 - lines[q + 6]) / Glaciers.FORE_FADE;
                    double end = 1 - Glaciers.FORE_RAGGED * (0.5 + 0.5 * core.util.Noise.simplex(0x52414747L, x / FIELD_RAG, z / FIELD_RAG));
                    if (d < hw * lines[q + 6] && along < end) field = Math.max(field, lines[q + 6]);
                    // Its sides: lateral moraines on down the old path as far as the moraine ground goes (the user,
                    // 2026-12-14, seed 8317323420296911059 at -13228 122 7527: "the lateral moraines should go about as far
                    // as this floor"; they ended with today's ice), lower towards its end.
                    // Beside the piece only (not round its ends: that ran a ridge across the valley), and not
                    // inside another piece's ground (where two pieces meet).
                    inside = Math.max(inside, hw * lines[q + 6] - d);
                    double side = Math.abs(d - (hw + SIDE_OUT)) / SIDE_HALF;
                    double tt = segT(x, z, lines[q], lines[q + 1], lines[q + 2], lines[q + 3]);
                    if (side < 1 && along < end && (tt > 0 || joined(lines, q, false)) && (tt < 1 || joined(lines, q, true)))
                        sideRidge = Math.max(sideRidge, MORAINE_H * (0.5 + 0.5 * lines[q + 6]) * (0.5 + 0.5 * Math.cos(Math.PI * side)));
                }
                else if (d < hw) ridge = Math.max(ridge, lines[q + 6] * (1 - (d / hw) * (d / hw)));
            }
            // Not deep inside another piece's ground; fading out over the second half of SIDE_HALF in (it was cut
            // off there, a wall as high as the ridge).
            ridge = Math.max(ridge, sideRidge * (1 - core.util.Noise.smoothstep(0.5 * SIDE_HALF, SIDE_HALF, inside)));
            // The moraine ground the ice left melting back: low hummocks of gravel and stones.
            if (field > 0) ridge = Math.max(ridge, FIELD_H * field * Math.max(0, (core.util.Noise.simplex(0x48554D4BL, x / FIELD_WAVE, z / FIELD_WAVE) - FIELD_SPARSE) / (1 - FIELD_SPARSE)));
            int g = p.groundY[k];
            double e = Glaciers.NO_ICE, ground = 0;
            if (f.any) {
                // The ice's surface, smooth between the nodes (cubic B-spline: bilinear showed the node squares), over the smooth ground.
                Region r = m.regionAt(x, z);
                ground = sea + Math.max(0, r.smoothHeight(r.toU(x), r.toV(z)) / s.yScale);
                e = sea + smooth(s, f, f.surf, x, z) - ground;
            }
            if (e >= -MORAINE_W) {
                double top = ground + e;
                int base = p.hasWater(k) || ocean ? Math.max(g, p.waterY[k]) : g;
                // A glacier over a lake lies on its water: its surface, smooth over the lake's
                // floor, sank under the water, so the glacier vanished into the lake and came out
                // below it as a glacier in the river with no mountains above it (the user,
                // 2026-12-12, seed 5 at -14419 -14374).
                if (!ocean && p.hasWater(k) && (p.flags[k] & (ColumnPatch.LAKE | ColumnPatch.POND)) != 0 && top - g >= MIN_ICE && top - base < MIN_ICE)
                    top = base + Math.min(LAKE_ICE, top - g);
                if (top - base >= MIN_ICE) {
                    if (m.volcanoHeat(x, z) > 0) continue;
                    int t = (int) Math.floor(Math.min(top, base + MAX_THICK));
                    p.iceTopY[k] = (short) t;
                    continue;
                }
            }
            if (ocean) {
                if (f.any) berg(s, f, p, k, bx, bz);
                continue;
            }
            if (wet) continue;
            // Lateral moraine: just outside the ice, where it melts, by real ice.
            double lat = 0;
            if (e > -MORAINE_W && e <= 0) {
                double melt = -sample(s, f, f.margin, x, z), big = sample(s, f, f.near, x, z);
                if (melt > 0 && big >= MORAINE_ICE) {
                    double rg = 1 - Math.abs(e + MORAINE_W / 2) / (MORAINE_W / 2);
                    lat = MORAINE_H * rg * Math.min(1, melt / 0.05) * Math.min(1, (big - MORAINE_ICE) / MORAINE_ICE + 0.5);
                }
            }
            int add = (int) Math.round(Math.max(lat, ridge) * core.util.Noise.smoothstep(0, WATER_NOTCH, p.waterDist[k] & 0xff));
            // The ice's edge scraped the ground bare: no soil between a glacier and its moraine
            // (the user, 2026-12-12, seed 5 at -15771 -14894: "there should not be grass in contact
            // with a valley glacier as it would have been scraped away"): its stones, not raised.
            boolean scour = field > 0 || f.any && e > -MORAINE_W && sample(s, f, f.near, x, z) >= MIN_ICE;
            if (add <= 0 && !scour) continue;
            if (m.volcanoHeat(x, z) > 0) continue;
            if (add <= 0) { p.moraine[k] = ColumnPatch.SCOURED; continue; }
            p.groundY[k] = (short) (g + add);
            p.moraine[k] = (byte) add;
        }
    }

    /** An iceberg over ocean column k (block bx, bz), if one lies there. */
    private static void berg(WorldSettings s, Field f, ColumnPatch p, int k, int bx, int bz) {
        int cx = Math.floorDiv(bx, BERG_CELL), cz = Math.floorDiv(bz, BERG_CELL);
        double best = 0;
        for (int dz = -1; dz <= 1; dz++)
            for (int dx = -1; dx <= 1; dx++) {
                long h = core.util.Hash.of(0x42455247L, cx + dx, cz + dz);
                double ux = (cx + dx + 0.2 + 0.6 * core.util.Hash.unit(h)) * BERG_CELL, uz = (cz + dz + 0.2 + 0.6 * core.util.Hash.unit(core.util.Hash.mix(h))) * BERG_CELL;
                double b = sample(s, f, f.berg, ux, uz);
                if (b <= 0.02) continue;
                long h2 = core.util.Hash.mix(core.util.Hash.mix(h));
                if (core.util.Hash.unit(h2) >= BERG_CHANCE * Math.min(1, b * 1.5)) continue;
                double u3 = core.util.Hash.unit(core.util.Hash.mix(h2)), u4 = core.util.Hash.unit(core.util.Hash.mix(core.util.Hash.mix(h2)));
                double rad = BERG_R * (0.35 + 0.65 * u3) * (0.5 + 0.5 * b);
                double d = Math.hypot(bx + 0.5 - ux, bz + 0.5 - uz);
                if (d >= rad) continue;
                double hgt = (1 + (BERG_H - 1) * u4 * b) * Math.sqrt(1 - (d / rad) * (d / rad));
                best = Math.max(best, hgt);
            }
        if (best < 1) return;
        p.iceTopY[k] = (short) (p.waterY[k] + (int) Math.round(best));
    }

    /** Is there ice within r blocks of (x, z)? (Trees keep off it: dev.resonic TreeFeatureMixin.) */
    public static boolean nearIce(WorldModel m, int x, int z, int r) {
        for (int dz = -r; dz <= r; dz += r)
            for (int dx = -r; dx <= r; dx += r) {
                int px = x + dx, pz = z + dz;
                ColumnPatch c = m.chunk(px >> 4, pz >> 4);
                if (c.hasIce(c.index(px, pz))) return true;
            }
        return false;
    }

    /** Ice thickness at world (x, z) for the map (blocks; over the smooth ground or the sea). */
    public static double thicknessAt(WorldModel m, double x, double z) {
        return thicknessAt(m, x, z, null);
    }

    /** As thicknessAt; cache (length 1, or null) keeps the last node grid, for pixels in the same node. */
    public static double thicknessAt(WorldModel m, double x, double z, Object[] cache) {
        WorldSettings s = m.settings;
        Region r = m.regionAt(x, z);
        if (r.iceEx == null) return 0;
        long gi0 = nodeOfX(s, x) - 2, gj0 = nodeOfZ(s, z) - 2;
        Field f = cache != null && cache[0] instanceof Field c && c.gi0 == gi0 && c.gj0 == gj0 ? c : field(m, gi0, gj0, 5);
        if (cache != null) cache[0] = f;
        if (!f.any) return 0;
        double e = smooth(s, f, f.surf, x, z) - Math.max(0, r.smoothHeight(r.toU(x), r.toV(z))) / s.yScale;
        if (e < MIN_ICE || m.volcanoHeat(x, z) > 0) return 0;
        return Math.min(MAX_THICK, e);
    }
}
