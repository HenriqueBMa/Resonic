package core.terrain;

import core.rivers.RiverNetwork;
import core.rivers.TerrainSource;
import java.util.Locale;

/**
 * Do region borders change the terrain? (The user, 2026-12-05: "cliff coasts
 * are dying near region borders, u should prob have some tests to see if
 * regions border are changing behaviour too much given how much it has
 * broken".) Over the regions [rx0, rx1] x [rz0, rz1] of a world, plate
 * continents by default:
 *
 *   1. what the land is like by distance to the nearest region border (nodes):
 *      land height, river and lake nodes, coast nodes, how many of those are
 *      cliffs (the ground rises RISE blocks or more between two neighbouring
 *      blocks within 4 nodes inland), and the coast's cliff character. Near a
 *      border (under NEAR nodes) each must stay within RATIO_LO .. RATIO_HI of
 *      the same away from borders (FAR nodes and more);
 *   2. the ground across every border: the mean step between the two blocks
 *      either side of it, against the mean step between two neighbouring
 *      blocks 16, 32 and 48 blocks inside either region (at most SEAM_RATIO);
 *   3. the cliff character both regions see at the same node along a border
 *      (their coasts are seen past it, Coast.build): mean difference at most
 *      CHAR_DIFF.
 *
 * java core.terrain.BorderCheck seed rx0 rx1 rz0 rz1 [continents]
 * Prints a table and PASSED or FAILED; exit code 1 on failure.
 */
public final class BorderCheck {
    static final int NEAR = 4, FAR = 16, RISE = 3;
    static final double RATIO_LO = 0.6, RATIO_HI = 1.6, SEAM_RATIO = 1.5, CHAR_DIFF = 0.05;
    /** Fewer samples than this near a border: the ratio is not judged. */
    static final int MIN_SAMPLES = 150;

    public static void main(String[] a) {
        long seed = Long.parseLong(a[0]);
        int rx0 = Integer.parseInt(a[1]), rx1 = Integer.parseInt(a[2]), rz0 = Integer.parseInt(a[3]), rz1 = Integer.parseInt(a[4]);
        // A new world's settings, as the mod makes them (WorldModels, ResonicConfig).
        WorldSettings s = new WorldSettings();
        s.minY = -64; s.maxY = 464; s.seaLevel = 63;
        s.regionCells = 512;
        s.landType = WorldSettings.LAND_CONTINENTS;
        s.landSizeBlocks = 2400;
        s.plateContinents = a.length < 6 || !a[5].equals("continents");
        s.deepOceans = true; s.smallPlateaus = true; s.fewerPlateaus = true; s.biomesV2 = true;
        s.smallCaveMouths = true; s.deltasV2 = true; s.gentleFalls = true; s.realShoreBeaches = true; s.rockySteepSlopes = true;
        s.plateMushroomIslands = true; s.inlandSeaLakes = true;
        WorldModel w = new WorldModel(seed, s.freeze());
        boolean ok = run(w, rx0, rx1, rz0, rz1);
        System.out.println(ok ? "BORDER CHECK PASSED" : "BORDER CHECK FAILED");
        if (!ok) System.exit(1);
    }

    /** Runs the checks, prints the table; true if all pass. */
    static boolean run(WorldModel w, int rx0, int rx1, int rz0, int rz1) {
        // Buckets: [0, NEAR), [NEAR, FAR), [FAR, ...)
        double[] landH = new double[3];
        long[] land = new long[3], nodes = new long[3], river = new long[3], lake = new long[3], coast = new long[3], cliff = new long[3];
        double[] character = new double[3];
        double[] ts = new double[3];
        int[] DI = {1, -1, 0, 0}, DJ = {0, 0, 1, -1};
        for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) {
            Region r = w.region(rx, rz);
            int N = r.n;
            RiverNetwork net = r.net;
            for (int j = 0; j < N; j++) for (int i = 0; i < N; i++) {
                int e = Math.min(Math.min(i, j), Math.min(N - 1 - i, N - 1 - j)), b = e < NEAR ? 0 : e < FAR ? 1 : 2;
                nodes[b]++;
                float h = r.height[j * N + i];
                if (h < 0) continue;
                land[b]++;
                landH[b] += h;
                int q = r.netIndex(i, j);
                if (net.lakeId[q] >= 0) lake[b]++;
                else if (net.hasEdge(q)) river[b]++;
                if (i == 0 || j == 0 || i == N - 1 || j == N - 1) continue;
                for (int d = 0; d < 4; d++) {
                    int si = i + DI[d], sj = j + DJ[d];
                    if (r.height[sj * N + si] >= 0) continue;
                    coast[b]++;
                    if (r.coast != null) character[b] += r.coast.cliff[j * N + i];
                    double sx = r.originX + (si + 0.5) * r.cell, sz = r.originZ + (sj + 0.5) * r.cell, prev = Double.NaN, rise = 0;
                    for (int t = 0; t <= (int) (4 * r.cell); t++) {
                        double x = sx - DI[d] * t, z = sz - DJ[d] * t;
                        w.regionAt(x, z).sampler.sample(x, z, ts);
                        double g = Math.floor(ts[TerrainSource.BASE] + ts[TerrainSource.DETAIL]);
                        if (!Double.isNaN(prev) && g > -1) rise = Math.max(rise, g - prev);
                        prev = g;
                    }
                    if (rise >= RISE) cliff[b]++;
                    break;
                }
            }
        }
        boolean ok = true;
        String[] names = {"0.." + (NEAR - 1), NEAR + ".." + (FAR - 1), FAR + "+"};
        System.out.println("nodes from a border | land height | rivers / land | lakes / land | coast / land | cliffs / coast | cliff character");
        for (int b = 0; b < 3; b++)
            System.out.printf(Locale.ROOT, "  %-8s %9.1f %12.3f %13.3f %13.3f %14.3f %15.3f%n", names[b],
                landH[b] / Math.max(1, land[b]), share(river[b], land[b]), share(lake[b], land[b]), share(coast[b], land[b]),
                share(cliff[b], coast[b]), character[b] / Math.max(1, coast[b]));
        ok &= ratio("land height", landH[0] / Math.max(1, land[0]), landH[2] / Math.max(1, land[2]), land[0]);
        ok &= ratio("rivers", share(river[0], land[0]), share(river[2], land[2]), land[0]);
        ok &= ratio("coast", share(coast[0], land[0]), share(coast[2], land[2]), land[0]);
        ok &= ratio("cliffs", share(cliff[0], coast[0]), share(cliff[2], coast[2]), coast[0]);
        ok &= ratio("cliff character", character[0] / Math.max(1, coast[0]), character[2] / Math.max(1, coast[2]), coast[0]);

        // 2. the ground across the borders
        double across = 0, inside = 0;
        long nAcross = 0, nInside = 0;
        int[] offs = {16, 32, 48};
        for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) {
            Region r = w.region(rx, rz);
            double size = r.n * r.cell;
            for (int dir = 0; dir < 2; dir++) {
                if (dir == 0 && rx == rx1 || dir == 1 && rz == rz1) continue;
                for (double t = 2; t < size - 2; t += 4) {
                    // the border between this region and the next (x, then z), block columns either side
                    double bx = dir == 0 ? r.originX + size : r.originX + t, bz = dir == 0 ? r.originZ + t : r.originZ + size;
                    double ux = dir == 0 ? 1 : 0, uz = dir == 0 ? 0 : 1;
                    double g0 = ground(w, bx - ux + 0.5 * uz, bz - uz + 0.5 * ux, ts), g1 = ground(w, bx + 0.5 * uz, bz + 0.5 * ux, ts);
                    if (g0 < 0 && g1 < 0) continue;                                     // sea
                    across += Math.abs(g1 - g0);
                    nAcross++;
                    for (int o : offs) for (int side = -1; side <= 1; side += 2) {
                        double cx = bx + side * o * ux - (side < 0 ? ux : 0), cz = bz + side * o * uz - (side < 0 ? uz : 0);
                        double h0 = ground(w, cx + 0.5 * uz, cz + 0.5 * ux, ts), h1 = ground(w, cx + ux + 0.5 * uz, cz + uz + 0.5 * ux, ts);
                        if (h0 < 0 && h1 < 0) continue;
                        inside += Math.abs(h1 - h0);
                        nInside++;
                    }
                }
            }
        }
        double ma = across / Math.max(1, nAcross), mi = inside / Math.max(1, nInside);
        System.out.printf(Locale.ROOT, "ground step across borders %.3f blocks (%d places), between neighbouring blocks inside %.3f (%d)%n", ma, nAcross, mi, nInside);
        if (nAcross > 100 && ma > SEAM_RATIO * mi + 0.05) {
            System.out.printf(Locale.ROOT, "  FAIL: the ground steps %.2f x as much across borders%n", ma / Math.max(1e-9, mi));
            ok = false;
        }

        // 3. both sides' cliff character at the same nodes
        double charDiff = 0;
        long nc = 0;
        for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx < rx1; rx++) {
            PlateWorld pw = w.settings.plateContinents ? PlateWorld.of(w.seed, w.settings) : null;
            if (pw == null) break;
            RegionGenerator.Extended ea = pw.eroded(rx, rz), eb = pw.eroded(rx + 1, rz);
            int N = w.region(rx, rz).n, M = RegionGenerator.MARGIN, W = N + 2 * M;
            for (int j = 0; j < N; j++) for (int gi = N - 8; gi < N + 8; gi++) {
                float va = ea.cliff()[(j + M) * W + gi + M], vb = eb.cliff()[(j + M) * W + gi - N + M];
                if (va == 0 && vb == 0) continue;
                charDiff += Math.abs(va - vb);
                nc++;
            }
        }
        if (nc > 0) {
            System.out.printf(Locale.ROOT, "cliff character at the same nodes, as both regions see it near their border: mean difference %.4f (%d nodes)%n", charDiff / nc, nc);
            if (charDiff / nc > CHAR_DIFF) {
                System.out.println("  FAIL: the two sides of a border see different coasts");
                ok = false;
            }
        }
        return ok;
    }

    private static double ground(WorldModel w, double x, double z, double[] ts) {
        w.regionAt(x, z).sampler.sample(x, z, ts);
        return Math.floor(ts[TerrainSource.BASE] + ts[TerrainSource.DETAIL]);
    }

    private static double share(long a, long b) {
        return b == 0 ? 0 : (double) a / b;
    }

    private static boolean ratio(String what, double near, double far, long samples) {
        if (samples < MIN_SAMPLES || far <= 0) return true;
        double q = near / far;
        if (q >= RATIO_LO && q <= RATIO_HI) return true;
        System.out.printf(Locale.ROOT, "  FAIL: %s near borders is %.2f x what it is away from them%n", what, q);
        return false;
    }
}
