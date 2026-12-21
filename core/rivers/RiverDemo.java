package core.rivers;

import core.util.GridSpline;
import core.util.Hash;
import core.util.Noise;
import core.util.Png;

/**
 * Standalone check of the river system on a synthetic island (plain noise, no
 * erosion: deliberately ugly terrain with many pits, to stress lakes and
 * awkward channels). For the real terrain see core.terrain.TerrainDemo.
 *
 * Run from the project root:
 *   javac -d out/classes core/util/*.java core/rivers/*.java
 *   java -cp out/classes core.rivers.RiverDemo [seed] [widthCoeff] [heightMultiplier]
 *
 * Writes out/rivers_overview.png (whole island, 4 px per node) and
 * out/rivers_detail.png (block resolution), then verifies:
 *   - every land node drains to the sea, water levels never rise downstream;
 *   - invariants I1-I3 hold for every column;
 *   - rasterizing chunk by chunk in random order equals rasterizing at once.
 */
public final class RiverDemo {
    static final int N = 160;            // nodes per side
    static final double CELL = 16;       // blocks per node

    public static void main(String[] args) throws Exception {
        long seed = args.length > 0 ? Long.parseLong(args[0]) : 12345L;
        boolean ok = true;

        // ---- synthetic island -------------------------------------------------
        float[] height = new float[N * N];
        for (int j = 0; j < N; j++) {
            for (int i = 0; i < N; i++) {
                double u = (i + 0.5) / N * 2 - 1, v = (j + 0.5) / N * 2 - 1;
                double r2 = u * u + v * v;
                double hgt = 95 * (1 - 1.5 * r2) + 42 * Noise.fbm(seed, u * 2.6, v * 2.6, 5) - 8;
                if (i < 3 || j < 3 || i >= N - 3 || j >= N - 3) hgt = -30;
                height[j * N + i] = (float) hgt;
            }
        }

        // ---- hydrology --------------------------------------------------------
        long t0 = System.nanoTime();
        FlowField flow = FlowRouter.route(N, N, height);
        FlowRouter.accumulate(flow, null);
        RiverParams params = new RiverParams();
        // Optional stress knobs: wider rivers and taller terrain produce more lips and corner cases.
        if (args.length > 1) params.widthCoeff = Double.parseDouble(args[1]);
        if (args.length > 2) {
            float k = Float.parseFloat(args[2]);
            for (int c = 0; c < height.length; c++) if (height[c] > 0) height[c] *= k;
            flow = FlowRouter.route(N, N, height);
            FlowRouter.accumulate(flow, null);
        }
        final float[] hh = height;
        GridSpline.Nodes nodes = (i, j) -> (i < 0 || j < 0 || i >= N || j >= N) ? -30 : hh[j * N + i];
        RiverNetwork net = new RiverNetwork(flow, height, CELL, seed, params,
            (lx, lz) -> GridSpline.sample(nodes, lx / CELL - 0.5, lz / CELL - 0.5));
        System.out.printf("hydrology for %d x %d nodes: %.1f ms, %d lakes%n", N, N, (System.nanoTime() - t0) / 1e6, net.lakeLevel.length);

        // check: drains to sea, monotone
        int bad = 0;
        for (int c : flow.order) {
            int r = flow.receiver[c];
            if (r < 0) { bad++; continue; }
            if (flow.filled[r] > flow.filled[c]) bad++;
            if (!flow.isOcean(r) && net.level[r] > net.level[c]) bad++;
            if (!flow.isOcean(r) && flow.rank[r] >= flow.rank[c]) bad++;
        }
        ok &= report("node graph: receivers lead downhill to the sea", bad == 0, bad);

        // ---- terrain source: B-spline of the nodes + a little detail -----------
        TerrainSource terrain = (x, z, out) -> {
            out[TerrainSource.BASE] = GridSpline.sample(nodes, x / CELL - 0.5, z / CELL - 0.5);
            out[TerrainSource.DETAIL] = 2.5 * Noise.fbm(seed + 77, x / 40.0, z / 40.0, 4);
            out[TerrainSource.RUGGEDNESS] = 0.5;
        };
        RiverRasterizer raster = new RiverRasterizer(net, terrain, params, 0, 0);

        // ---- overview image ----------------------------------------------------
        writeOverview(net, "out/rivers_overview.png");

        // ---- detail render: one big patch --------------------------------------
        int size = 1024;
        int ax = pickDetailOrigin(net, size), az = (int) (N * CELL / 2 - size / 2);
        t0 = System.nanoTime();
        ColumnPatch whole = raster.rasterize(ax, az, size, size);
        double msWhole = (System.nanoTime() - t0) / 1e6;
        writeDetail(whole, params, "out/rivers_detail.png");

        // ---- check invariants --------------------------------------------------
        int[] ground = new int[size * size], level = new int[size * size];
        int river = 0, lake = 0, rocks = 0;
        for (int i = 0; i < size * size; i++) {
            ground[i] = whole.groundY[i] - params.seaTopY;
            level[i] = whole.hasWater(i) ? whole.waterY[i] - params.seaTopY : SealPass.NONE;
            if ((whole.flags[i] & ColumnPatch.RIVER) != 0) river++;
            if ((whole.flags[i] & ColumnPatch.LAKE) != 0) lake++;
            if ((whole.flags[i] & ColumnPatch.ROCK) != 0) {
                rocks++;
                if (System.getProperty("rocks") != null && rocks <= 12) {
                    // Diagnostic (-Drocks): where rocks are and what is around them.
                    int x = i % size, z = i / size;
                    StringBuilder sb = new StringBuilder();
                    for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                        int q = (z + dz) * size + (x + dx);
                        if (q < 0 || q >= size * size) continue;
                        sb.append(whole.hasWater(q) ? ((whole.flags[q] & ColumnPatch.LAKE) != 0 ? "L" : "r") + (whole.poolY[q] - params.seaTopY) : "#").append(' ');
                    }
                    int ni = (int) ((ax + x) / CELL), nj = (int) ((az + z) / CELL);
                    System.out.printf("   rock at %d %d (node %d %d, lake id there %d): 3x3 %s%n", ax + x, az + z, ni, nj,
                        net.lakeId[nj * N + ni], sb);
                }
            }
        }
        int[] v = SealPass.verify(whole, params.seaTopY);
        ok &= report("I1 water has a bed below it", v[0] == 0, v[0]);
        ok &= report("I2 banks at least as high as adjacent water", v[1] == 0, v[1]);
        ok &= report("I3 no water cell with two higher water neighbours", v[2] == 0, v[2]);
        System.out.printf("   river columns %d, lake columns %d, rocks %d (%.2f%% of water)%n",
            river, lake, rocks, 100.0 * rocks / Math.max(1, river + lake));
        System.out.printf("   ramp columns %d, step-foot (curtain) columns %d, flowing blocks without a feeding neighbour %d%n", v[4], v[5], v[3]);

        // ---- check chunk independence ------------------------------------------
        int chunks = size / 16;
        int[] perm = new int[chunks * chunks];
        for (int i = 0; i < perm.length; i++) perm[i] = i;
        for (int i = perm.length - 1; i > 0; i--) {           // deterministic shuffle
            int j = (int) (Hash.unit(Hash.of(seed, i)) * (i + 1));
            int tmp = perm[i]; perm[i] = perm[j]; perm[j] = tmp;
        }
        int mismatches = 0;
        t0 = System.nanoTime();
        for (int k : perm) {
            int cx = k % chunks, cz = k / chunks;
            ColumnPatch cp = raster.rasterize(ax + cx * 16, az + cz * 16, 16, 16);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int a = z * 16 + x, b = (cz * 16 + z) * size + cx * 16 + x;
                    if (cp.groundY[a] != whole.groundY[b] || cp.waterY[a] != whole.waterY[b]
                        || cp.flags[a] != whole.flags[b] || cp.sealBottomY[a] != whole.sealBottomY[b]
                        || cp.overhang[a] != whole.overhang[b] || cp.poolY[a] != whole.poolY[b] || cp.flow[a] != whole.flow[b]) mismatches++;
                }
            }
        }
        double msChunks = (System.nanoTime() - t0) / 1e6;
        ok &= report("chunk-by-chunk in random order equals one big patch", mismatches == 0, mismatches);
        System.out.printf("   timing: %.3f ms per chunk standalone, %.3f ms per chunk in bulk%n",
            msChunks / perm.length, msWhole / perm.length);

        // ---- 4x zoom around the river column nearest the window centre ----------
        int zc = size / 2 * size + size / 2, bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < size * size; i++) {
            if ((whole.flags[i] & ColumnPatch.RIVER) == 0 || level[i] <= 0) continue;
            int dx = i % size - size / 2, dz = i / size - size / 2;
            if (dx * dx + dz * dz < bestDist) { bestDist = dx * dx + dz * dz; zc = i; }
        }
        int zx = Math.max(0, Math.min(size - 192, zc % size - 96)), zz = Math.max(0, Math.min(size - 192, zc / size - 96));
        writeDetail(raster.rasterize(ax + zx, az + zz, 192, 192), params, "out/rivers_zoom.png", 4);

        System.out.println(ok ? "ALL CHECKS PASSED" : "SOME CHECKS FAILED");
        if (!ok) System.exit(1);
    }

    static boolean report(String name, boolean pass, int count) {
        System.out.println((pass ? "[ok]   " : "[FAIL] ") + name + (pass ? "" : "  (violations: " + count + ")"));
        return pass;
    }

    /** Picks an x origin so the detail window contains the biggest river mouth region. */
    static int pickDetailOrigin(RiverNetwork net, int size) {
        int bestI = N / 2;
        float bestQ = 0;
        for (int c : net.flow.order) {
            if (c / N > N / 2 - 20 && c / N < N / 2 + 20 && net.flow.discharge[c] > bestQ) {
                bestQ = net.flow.discharge[c];
                bestI = c % N;
            }
        }
        int x = (int) (bestI * CELL - size / 2);
        return Math.max(0, Math.min((int) (N * CELL) - size, x)) & ~15;
    }

    // ------------------------------------------------------------------------
    // Images
    // ------------------------------------------------------------------------

    static int landColor(double hgt) {
        if (hgt < 2) return 0xD8CFA0;
        if (hgt < 30) return Png.mix(0x6FA352, 0x4E8A3C, hgt / 30);
        if (hgt < 80) return Png.mix(0x4E8A3C, 0x8C8454, (hgt - 30) / 50);
        if (hgt < 140) return Png.mix(0x8C8454, 0x8A8A8A, (hgt - 80) / 60);
        return Png.mix(0x8A8A8A, 0xFFFFFF, Math.min(1, (hgt - 140) / 60));
    }

    static void writeOverview(RiverNetwork net, String path) throws Exception {
        int S = 4, W = N * S;
        int[] img = new int[W * W];
        for (int y = 0; y < W; y++) {
            for (int x = 0; x < W; x++) {
                int i = x / S, j = y / S, c = j * N + i;
                double hgt = net.terrain[c];
                int col;
                if (net.flow.isOcean(c)) col = Png.mix(0x3A6EA5, 0x1B3A63, Math.min(1, -hgt / 40));
                else if (net.lakeId[c] >= 0) col = 0x4C9BE8;
                else {
                    int ip = Math.min(N - 1, i + 1), jp = Math.min(N - 1, j + 1);
                    double shade = 1 + 0.035 * ((net.terrain[c] - net.terrain[j * N + ip]) + (net.terrain[c] - net.terrain[jp * N + i]));
                    col = Png.shade(landColor(hgt), Noise.clamp(shade, 0.6, 1.4));
                }
                img[y * W + x] = col;
            }
        }
        RiverNetwork.Edge e = new RiverNetwork.Edge();
        for (int a = 0; a < N * N; a++) {
            if (!net.hasEdge(a)) continue;
            net.edge(a, e);
            int steps = (int) (e.arcLen / CELL * S * 2) + 2;
            double[] pt = new double[4];
            for (int s = 0; s <= steps; s++) {
                double t = s / (double) steps;
                net.curvePoint(a, t, pt);
                double x = pt[0] / CELL * S, y = pt[1] / CELL * S;
                int rad = (int) Math.round((e.wa + (e.wb - e.wa) * t) / CELL * S);
                for (int dy = -rad; dy <= rad; dy++) {
                    for (int dx = -rad; dx <= rad; dx++) {
                        int xx = (int) x + dx, yy = (int) y + dy;
                        if (xx >= 0 && yy >= 0 && xx < W && yy < W) img[yy * W + xx] = 0x1E5FD0;
                    }
                }
            }
        }
        Png.write(path, W, W, img);
        System.out.println("wrote " + path);
    }

    public static void writeDetail(ColumnPatch p, RiverParams params, String path) throws Exception {
        writeDetail(p, params, path, 1);
    }

    public static void writeDetail(ColumnPatch p, RiverParams params, String path, int zoom) throws Exception {
        int[] img = new int[p.w * p.h];
        for (int z = 0; z < p.h; z++) {
            for (int x = 0; x < p.w; x++) {
                int i = z * p.w + x;
                int g = p.groundY[i] - params.seaTopY;
                int col;
                if ((p.flags[i] & ColumnPatch.ROCK) != 0) {
                    col = 0xE03030;
                } else if (p.hasWater(i)) {
                    int l = p.waterY[i] - params.seaTopY;
                    // -Ddepth: shade all water by depth (light = shallow, dark = 16+ deep), to look at beds.
                    if (System.getProperty("depth") != null) col = Png.mix(0x9AD4FF, 0x0B2550, Math.min(1, (l - g - 1) / 16.0));
                    else if (l == 0) col = Png.mix(0x3A6EA5, 0x1B3A63, Math.min(1, (l - g) / 25.0));
                    // Alternate brightness per level so every lip is visible as a line.
                    else col = (l & 1) == 0 ? 0x3F8FE0 : 0x66B2F5;
                } else {
                    int gx = p.groundY[z * p.w + Math.min(p.w - 1, x + 1)] - params.seaTopY;
                    int gz = p.groundY[Math.min(p.h - 1, z + 1) * p.w + x] - params.seaTopY;
                    col = Png.shade(landColor(g), Noise.clamp(1 + 0.12 * ((g - gx) + (g - gz)), 0.55, 1.45));
                }
                img[i] = col;
            }
        }
        if (zoom > 1) {
            int[] big = new int[p.w * zoom * p.h * zoom];
            for (int y = 0; y < p.h * zoom; y++)
                for (int x = 0; x < p.w * zoom; x++) big[y * p.w * zoom + x] = img[(y / zoom) * p.w + x / zoom];
            Png.write(path, p.w * zoom, p.h * zoom, big);
        } else {
            Png.write(path, p.w, p.h, img);
        }
        System.out.println("wrote " + path);
    }
}
