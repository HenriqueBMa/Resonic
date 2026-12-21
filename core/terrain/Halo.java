package core.terrain;

/**
 * The global values round a region's border (plate worlds only): for every
 * node within B of the border, inside or out, PlateWorld.edgeHeight, the
 * continentalness and the relief computed from edgeHeight alone. The region's
 * ring (PlateWorld.EDGE_RING rows) takes these, and so do its virtual nodes
 * (the B-spline and bilinear reads reach 2 nodes past the grid), so both
 * regions at a border read the same numbers there. Precomputed: no plate
 * lookups while sampling.
 */
final class Halo {
    /** Band half-width, nodes: ring + spline reach + 1 for the relief's neighbours. */
    static final int B = 3;
    final int n;
    private final float[] e, c, rel;

    Halo(PlateWorld pw, int rx, int rz, int n) {
        this.n = n;
        int w = n + 2 * B;
        e = new float[w * w];
        c = new float[w * w];
        rel = new float[w * w];
        for (int j = -B; j < n + B; j++) {
            for (int i = -B; i < n + B; i++) {
                if (!inBand(i, j)) continue;
                long gi = (long) rx * n + i, gj = (long) rz * n + j;
                e[idx(i, j)] = pw.edgeHeight(gi, gj);
                c[idx(i, j)] = (float) pw.cont(gi, gj);
            }
        }
        // Relief (largest step to a neighbour; 0 at sea, as RegionGenerator) where all 8 neighbours are in the band.
        for (int j = -B + 1; j < n + B - 1; j++) {
            for (int i = -B + 1; i < n + B - 1; i++) {
                if (!inBand(i, j) || Math.min(Math.min(i, j), Math.min(n - 1 - i, n - 1 - j)) > B - 2) continue;
                if (c[idx(i, j)] <= 0) continue;
                float m = 0, h = e[idx(i, j)];
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) m = Math.max(m, Math.abs(h - e[idx(i + di, j + dj)]));
                rel[idx(i, j)] = m;
            }
        }
    }

    private boolean inBand(int i, int j) {
        return Math.min(Math.min(i, j), Math.min(n - 1 - i, n - 1 - j)) < B;
    }

    private int idx(int i, int j) {
        int ii = Math.max(-B, Math.min(n + B - 1, i)), jj = Math.max(-B, Math.min(n + B - 1, j));
        return (jj + B) * (n + 2 * B) + ii + B;
    }

    /** Is local node (i, j) in the pinned ring? */
    static boolean ring(int n, int i, int j) {
        return Math.min(Math.min(i, j), Math.min(n - 1 - i, n - 1 - j)) < PlateWorld.EDGE_RING;
    }

    float height(int i, int j) { return e[idx(i, j)]; }
    float cont(int i, int j) { return c[idx(i, j)]; }
    float relief(int i, int j) { return rel[idx(i, j)]; }

    /** Virtual node height of a region: from the halo in plate worlds, else the shared sea floor. */
    static float virtual(Halo halo, long seed, WorldSettings s, int rx, int rz, int n, int i, int j) {
        return halo != null ? halo.height(i, j) : Region.borderHeight(seed, s, (long) rx * n + i, (long) rz * n + j);
    }
}
