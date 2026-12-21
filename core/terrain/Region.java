package core.terrain;

import core.rivers.RiverNetwork;
import core.rivers.RiverRasterizer;
import core.util.GridSpline;

/**
 * All coarse data of one region. Built by {@link RegionGenerator}; immutable
 * afterwards and safe to read from any thread.
 *
 * Node (i, j), 0 <= i, j < n, has its centre at world position
 *     originX + (i + 0.5) * cell,  originZ + (j + 0.5) * cell.
 * "Node-index space" (u, v) puts node (i, j) at exactly (i, j):
 *     u = (x - originX) / cell - 0.5.
 *
 * VIRTUAL NODES. Interpolation near the region edge needs nodes outside the
 * grid. They are not fetched from the neighbouring region; they are computed
 * from global functions ({@link #borderHeight}, sea-level temperature,
 * constants). The region's own outermost nodes hold exactly the same values
 * (border rule, see RegionLayout). So two neighbouring regions interpolate
 * identical numbers on both sides of their shared border.
 */
public final class Region implements GridSpline.Nodes {
    public final long seed;
    public final WorldSettings settings;
    public final int rx, rz, n;
    public final double cell, originX, originZ;

    /** Terrain height per node, final blocks relative to sea level (lake beds inside lakes). */
    public final float[] height;
    /** Continentalness: > 0 land, grows inland; -1.5 in the border sea. */
    public final float[] cont;
    /** Sea-level temperature, about -1..1. */
    public final float[] temp;
    /** Humidity 0..1. */
    public final float[] humid;
    /** Largest height difference to a neighbouring node, blocks; 0 for sea nodes. */
    public final float[] relief;
    /** Ice-age glaciers (Glaciers): ice flow per node and the depth they cut (base blocks); null where none were carved. */
    public float[] iceFlow, iceCut;
    /** Today's glaciers: how far their surface stands over each node's ground (Glaciers.today, base blocks; null: none). */
    public float[] iceEx;
    /** Icebergs off glaciers and ice sheets that reach the sea: how thick they lie over each sea node, 0 .. 1 (Glaciers.finish; null: none). */
    public float[] iceBerg;
    /**
     * Moraine ridges and medial moraines as line pieces in global node
     * coordinates (Glaciers.LINE_* per piece; null: none).
     */
    public float[] iceLines;

    public final RiverNetwork net;
    public final TerrainSampler sampler;
    public final RiverRasterizer rasterizer;
    /** Layout type (RegionLayout.CONTINENT etc.), for debugging and the preview. */
    public final int layoutType;
    /** Cliff coasts and river mouths (null: none). */
    public final Coast coast;

    /**
     * Where the land is a plateau, 0..1 per node, from the final heights (the
     * map's Plateau layer; the user: the old layer, RegionLayout's terrace
     * discs, had "NOTHING to do with" the real plateaus, like the big one on
     * seed 0 at 137 -1500): ground at least PL_HIGH above the sea, whose top
     * is fairly flat (height range within PL_FLAT_R nodes under PL_FLAT) and
     * which stands PL_ABOVE over the lowest ground within PL_LOW_R nodes; then
     * widened by PL_GROW nodes, so its edges and the land round them count
     * too. Computed once, on first use.
     */
    public float[] plateauField() {
        float[] p = plateau;
        if (p != null) return p;
        int nn = n * n;
        p = disk(plateauCore(), PL_GROW, true);
        // A 5 x 5 blur softens the edge.
        float[] b = new float[nn];
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
            double sum = 0;
            int cnt = 0;
            for (int dj = -2; dj <= 2; dj++) for (int di = -2; di <= 2; di++) {
                int ii = i + di, jj = j + dj;
                if (ii < 0 || jj < 0 || ii >= n || jj >= n) continue;
                sum += p[jj * n + ii];
                cnt++;
            }
            b[j * n + i] = height[j * n + i] < 0 ? 0f : (float) (sum / cnt);
        }
        plateau = b;
        return b;
    }

    /** plateauField before it is widened and blurred: the nodes that are plateau themselves. */
    float[] plateauCore() {
        int nn = n * n;
        double ys = settings.yScale;
        // Round neighbourhoods (disk) where the shape shows; square ones drew
        // squares on the map (the user). The lowland search (PL_LOW_R) only
        // decides "stands above", a square is fine there.
        float[] hi = disk(height, PL_FLAT_R, true), lo = disk(height, PL_FLAT_R, false), low = minFilter(height, PL_LOW_R);
        float[] p = new float[nn];
        for (int k = 0; k < nn; k++) {
            if (height[k] < 0) continue;
            double e = height[k] / ys, range = (hi[k] - lo[k]) / ys, above = (height[k] - Math.max(0, low[k])) / ys;
            p[k] = (float) (core.util.Noise.smoothstep(PL_HIGH - 6, PL_HIGH + 6, e)
                * (1.0 - core.util.Noise.smoothstep(PL_FLAT - 6, PL_FLAT + 6, range))
                * core.util.Noise.smoothstep(PL_ABOVE - 5, PL_ABOVE + 5, above));
        }
        return p;
    }

    /** Max (or min) of a over the disk of radius r nodes round every node. */
    private float[] disk(float[] a, int r, boolean max) {
        float[] out = new float[n * n];
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
            float m = max ? -Float.MAX_VALUE : Float.MAX_VALUE;
            for (int dj = -r; dj <= r; dj++) {
                int jj = j + dj;
                if (jj < 0 || jj >= n) continue;
                int w = (int) Math.floor(Math.sqrt(r * r + 0.5 - dj * dj));
                for (int ii = Math.max(0, i - w); ii <= Math.min(n - 1, i + w); ii++) {
                    float v = a[jj * n + ii];
                    m = max ? Math.max(m, v) : Math.min(m, v);
                }
            }
            out[j * n + i] = m;
        }
        return out;
    }

    private volatile float[] plateau;
    static final double PL_HIGH = 20, PL_FLAT = 16, PL_ABOVE = 14;
    static final int PL_FLAT_R = 3, PL_LOW_R = 16, PL_GROW = 4;

    private float[] maxFilter(float[] a, int r) { return filter(a, r, true); }
    private float[] minFilter(float[] a, int r) { return filter(a, r, false); }

    /** Max (or min) of a over the square of r nodes round every node: along rows, then columns. */
    private float[] filter(float[] a, int r, boolean max) {
        float[] row = new float[n * n], out = new float[n * n];
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
            float m = max ? -Float.MAX_VALUE : Float.MAX_VALUE;
            for (int q = Math.max(0, i - r); q <= Math.min(n - 1, i + r); q++) m = max ? Math.max(m, a[j * n + q]) : Math.min(m, a[j * n + q]);
            row[j * n + i] = m;
        }
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
            float m = max ? -Float.MAX_VALUE : Float.MAX_VALUE;
            for (int q = Math.max(0, j - r); q <= Math.min(n - 1, j + r); q++) m = max ? Math.max(m, row[q * n + i]) : Math.min(m, row[q * n + i]);
            out[j * n + i] = m;
        }
        return out;
    }

    /** Mushroom islands per node, 0..1 (RegionLayout.mushroomMask): their biome is mushroom fields. */
    public final float[] mushroom;

    /**
     * Share of a delta's zone at node position (u, v), 0 .. 1, bilinear between
     * the 4 nodes round it (see Deltas): its land, the low land round it and
     * its river's low banks. (Its land only at first: the river's carved banks
     * just behind a wave delta were flooded as river mouth, and the delta cut
     * that water off from the sea, a lake in the delta; the user: "why do wave
     * dominated deltas often have a lake in them?")
     */
    double deltaShare(double u, double v) {
        byte[] deltaKind = this.deltaZone;
        if (deltaKind == null) return 0;
        int i = (int) Math.floor(u), j = (int) Math.floor(v);
        double fx = u - i, fz = v - j, s = 0;
        for (int dj = 0; dj <= 1; dj++) for (int di = 0; di <= 1; di++) {
            int ii = i + di, jj = j + dj;
            if (ii < 0 || jj < 0 || ii >= n || jj >= n || deltaKind[jj * n + ii] == 0) continue;
            s += (di == 0 ? 1 - fx : fx) * (dj == 0 ? 1 - fz : fz);
        }
        return s;
    }

    /** Kind of delta land at node position (u, v) (the nearest node; 0 none), see Deltas. */
    int deltaAt(double u, double v) {
        int i = (int) Math.floor(u + 0.5), j = (int) Math.floor(v + 0.5);
        return deltaKind == null || i < 0 || j < 0 || i >= n || j >= n ? 0 : deltaKind[j * n + i];
    }
    /** Delta land per node: the DeltaScore kind of the delta that raised it, 0 where none (Deltas). */
    final byte[] deltaKind;
    /** The biome zone round each delta per node: its kind, 0 where none (Deltas: its land, and sea and low land near it). */
    final byte[] deltaZone;

    /**
     * Delta zone kind at node position (u, v), 0 for none: the kind of the
     * heaviest of the 4 nodes round it, where their blended share of zone
     * (with a little noise, so the edge is no node grid) is at least a half.
     */
    int deltaZoneAt(double u, double v, double wx, double wz) {
        if (deltaZone == null) return 0;
        int i = (int) Math.floor(u), j = (int) Math.floor(v), best = 0;
        double fx = u - i, fz = v - j, share = 0, bw = 0;
        for (int dj = 0; dj <= 1; dj++) for (int di = 0; di <= 1; di++) {
            int ii = i + di, jj = j + dj;
            if (ii < 0 || jj < 0 || ii >= n || jj >= n || deltaZone[jj * n + ii] == 0) continue;
            double wgt = (di == 0 ? 1 - fx : fx) * (dj == 0 ? 1 - fz : fz);
            share += wgt;
            if (wgt > bw) { bw = wgt; best = deltaZone[jj * n + ii]; }
        }
        return share + 0.25 * core.util.Noise.fbm(seed + 77, wx / 12.0, wz / 12.0, 2) >= 0.5 ? best : 0;
    }

    /** The deltas built in this region (Deltas), with their mouths and scores. */
    final java.util.List<Deltas.Built> deltas;

    Region(long seed, WorldSettings s, int rx, int rz, float[] height, float[] cont, float[] temp, float[] humid,
           float[] relief, RiverNetwork net, int layoutType, Coast coast, float[] mushroom, byte[] deltaKind, byte[] deltaZone,
           java.util.List<Deltas.Built> deltas, Halo halo, int apron) {
        this.halo = halo;
        this.apron = apron;
        this.mushroom = mushroom;
        this.deltaKind = deltaKind;
        this.deltaZone = deltaZone;
        this.deltas = deltas;
        this.coast = coast;
        this.seed = seed;
        this.settings = s;
        this.rx = rx;
        this.rz = rz;
        this.n = s.regionCells;
        this.cell = s.cellSize();
        this.originX = originOfX(rx, s);
        this.originZ = originOfZ(rz, s);
        this.height = height;
        this.cont = cont;
        this.temp = temp;
        this.humid = humid;
        this.relief = relief;
        this.net = net;
        this.layoutType = layoutType;
        this.sampler = new TerrainSampler(this);
        this.rasterizer = new RiverRasterizer(net, sampler, s.rivers, netOriginX(), netOriginZ());
    }

    /**
     * World x of the low edge of region column rx. Region 0 is centred on the
     * world origin, less the world's origin shift (WorldSettings.shiftX: the
     * grid of regions moved so that (0, 0) falls on a chosen spot of region
     * 0's continent; 0 unless WorldSettings.randomOrigin).
     */
    public static double originOfX(int rx, WorldSettings s) {
        return (rx - 0.5) * s.regionSize() - s.shiftX;
    }

    /** World z of the low edge of region row rz (see originOfX). */
    public static double originOfZ(int rz, WorldSettings s) {
        return (rz - 0.5) * s.regionSize() - s.shiftZ;
    }

    /** Index of the region column containing world x. */
    public static int regionOfX(double x, WorldSettings s) {
        return (int) Math.floor((x + s.shiftX) / s.regionSize() + 0.5);
    }

    /** Index of the region row containing world z. */
    public static int regionOfZ(double z, WorldSettings s) {
        return (int) Math.floor((z + s.shiftZ) / s.regionSize() + 0.5);
    }

    /** Height of a deep-sea border / virtual node, final blocks. Global: depends on no region. */
    static float borderHeight(long seed, WorldSettings s, long gi, long gj) {
        return (float) s.limitDepth(RegionLayout.oceanFloorBase(seed, gi, gj, s.deepOceans) * s.oceanDepth * s.yScale);
    }

    /** Node height with virtual nodes outside the grid. (GridSpline.Nodes) */
    @Override
    public double get(int i, int j) {
        if (i >= 0 && j >= 0 && i < n && j < n) return height[j * n + i];
        if (around != null && i >= -n && j >= -n && i < 2 * n && j < 2 * n) {
            int dx = i < 0 ? -1 : i >= n ? 1 : 0, dz = j < 0 ? -1 : j >= n ? 1 : 0;
            return around[dz + 1][dx + 1][(j - dz * n) * n + i - dx * n];
        }
        return halo != null ? halo.height(i, j) : borderHeight(seed, settings, (long) rx * n + i, (long) rz * n + j);
    }

    /**
     * Plate worlds: the node heights of this region and its 8 neighbours,
     * [dz + 1][dx + 1] (RegionGenerator.Ground), so the ground past the border
     * is the neighbour's own as far as anything here looks: the rasterizer's
     * search for hollows to fill reached past the halo's 3 nodes, where the
     * ground went flat, and the two regions at a border carved a pond's shore
     * differently (a step of up to 7 blocks; seed 12345 at -12290 -8262).
     * Their rings are the halo's, so the ground at the border is unchanged.
     * Null otherwise.
     */
    float[][][] around;

    /**
     * Plate worlds: the river network covers this many nodes past the region
     * on every side (RegionGenerator.APRON), so its grid is n + 2 apron wide and
     * its coordinates count from netOriginX/Z; 0 otherwise.
     */
    public final int apron;

    /** World x of the river network's grid origin (its blocks-from-origin coordinates count from here). */
    public double netOriginX() { return originX - apron * cell; }
    public double netOriginZ() { return originZ - apron * cell; }

    /** Index in the river network's arrays of region node (i, j). */
    public int netIndex(int i, int j) { return (j + apron) * net.w + i + apron; }

    /** Plate worlds: the global values round the border (Halo); null otherwise. */
    final Halo halo;

    public double toU(double worldX) {
        return (worldX - originX) / cell - 0.5;
    }

    public double toV(double worldZ) {
        return (worldZ - originZ) / cell - 0.5;
    }

    /**
     * Smooth terrain height at node-space position (u, v), blocks relative to
     * sea level: the B-spline through the node heights, with the faces of
     * cliff coasts (Coast.shape). Everything that builds or classifies the
     * ground uses this, the river network included (Coast.ground).
     */
    public double smoothHeight(double u, double v) {
        double s = naturalHeight(u, v);
        return coast == null ? s : coast.shape(u, v, s);
    }

    /** Plate worlds: the volcanoes (their part finer than the node grid is added to the B-spline); null otherwise. */
    Volcanoes.Field volcanoes;

    /** The B-spline through the node heights alone, without cliff faces. */
    public double naturalHeight(double u, double v) {
        double s = GridSpline.sample(this, u, v);
        return volcanoes == null ? s : s + volcanoes.residual(u, v, s);
    }

    /** Bilinear interpolation of a per-node array; {@code outside} is the virtual-node value. */
    public double bilinear(float[] a, double u, double v, float outside) {
        int i = (int) Math.floor(u), j = (int) Math.floor(v);
        double fx = u - i, fz = v - j;
        double a00 = at(a, i, j, outside), a10 = at(a, i + 1, j, outside);
        double a01 = at(a, i, j + 1, outside), a11 = at(a, i + 1, j + 1, outside);
        return (a00 * (1 - fx) + a10 * fx) * (1 - fz) + (a01 * (1 - fx) + a11 * fx) * fz;
    }

    private float at(float[] a, int i, int j, float outside) {
        if (i >= 0 && j >= 0 && i < n && j < n) return a[j * n + i];
        if (halo == null) return outside;
        // Plate worlds: land may cross the border. Continentalness and relief
        // are global there (Halo); other fields take the nearest node of the grid.
        if (a == cont) return halo.cont(i, j);
        if (a == relief) return halo.relief(i, j);
        return a[Math.max(0, Math.min(n - 1, j)) * n + Math.max(0, Math.min(n - 1, i))];
    }

    /** Sea-level temperature at (u, v), bilinear; virtual nodes use the global formula. */
    public double temperature(double u, double v) {
        int i = (int) Math.floor(u), j = (int) Math.floor(v);
        double fx = u - i, fz = v - j;
        return (tempAt(i, j) * (1 - fx) + tempAt(i + 1, j) * fx) * (1 - fz)
             + (tempAt(i, j + 1) * (1 - fx) + tempAt(i + 1, j + 1) * fx) * fz;
    }

    private float tempAt(int i, int j) {
        if (i >= 0 && j >= 0 && i < n && j < n) return temp[j * n + i];
        return (float) ClimateModel.seaLevelTemperature(seed, settings, (double) rx * n + i + 0.5, (double) rz * n + j + 0.5);
    }

    /**
     * True if the block-space point (grid-local lx, lz) lies inside a river
     * channel at least 2*minHalfWidth wide. Looks at the nodes around, as far
     * as the network's widest river can reach; used for the biome maps, not
     * for placing water.
     */
    public boolean inRiver(double lx, double lz, double minHalfWidth) {
        return inRiver(lx, lz, minHalfWidth, 0);
    }

    /** As above, counting points up to margin blocks outside the channel as inside. */
    public boolean inRiver(double lx, double lz, double minHalfWidth, double margin) {
        lx += apron * cell;                                               // network coordinates
        lz += apron * cell;
        int ci = (int) Math.floor(lx / cell), cj = (int) Math.floor(lz / cell);
        int reach = 2 + (int) Math.ceil((1.6 * net.maxHalfWidth + margin) / cell);   // rivers have no width cap
        for (int j = Math.max(0, cj - reach); j <= Math.min(net.h - 1, cj + reach); j++) {
            for (int i = Math.max(0, ci - reach); i <= Math.min(net.w - 1, ci + reach); i++) {
                int a = j * net.w + i;
                if (!net.hasEdge(a)) continue;
                double hw = net.edgeHalfWidth(a);                         // narrower along a split reach
                if (hw < minHalfWidth) continue;
                if (net.centreLineDistance(a, lx, lz) <= hw + margin) return true;
            }
        }
        if (net.nearSideChannel(lx, lz)) {                                // side channels of split rivers
            for (int s = 0; s < net.sidePieces(); s++) {
                double hw = net.sideHalfWidth(s);
                if (hw < minHalfWidth || !net.sidePieceNear(s, lx, lz, lx, lz, margin)) continue;
                if (net.sideCentreLineDistance(s, lx, lz) <= hw + margin) return true;
            }
        }
        return false;
    }

    /** Lake id of the node nearest to (u, v), or -1. */
    public int lakeAt(double u, double v) {
        int i = (int) Math.floor(u + 0.5), j = (int) Math.floor(v + 0.5);
        if (i < 0 || j < 0 || i >= n || j >= n) return -1;
        return net.lakeId[netIndex(i, j)];
    }
}
