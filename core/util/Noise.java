package core.util;

/**
 * Seeded 2D noise, stateless and thread-safe (no permutation tables; gradients
 * come from {@link Hash}). All functions are pure.
 *
 * Only +, -, *, /, floor and sqrt are used at sample time, so results are
 * bit-identical on every JVM. The gradient table is built with StrictMath.
 */
public final class Noise {
    private Noise() {}

    private static final double F2 = 0.5 * (Math.sqrt(3.0) - 1.0);
    private static final double G2 = (3.0 - Math.sqrt(3.0)) / 6.0;
    private static final int GRADS = 32;
    private static final double[] GX = new double[GRADS];
    private static final double[] GZ = new double[GRADS];
    static {
        for (int i = 0; i < GRADS; i++) {
            double a = 2.0 * StrictMath.PI * (i + 0.5) / GRADS;
            GX[i] = StrictMath.cos(a);
            GZ[i] = StrictMath.sin(a);
        }
    }

    private static double corner(long seed, int i, int j, double x, double z) {
        double t = 0.5 - x * x - z * z;
        if (t <= 0) return 0;
        // One cheap mixing round is enough for gradient selection.
        long h = seed ^ (i * 0x9E3779B97F4A7C15L) ^ (j * 0xC2B2AE3D27D4EB4FL);
        h = (h ^ (h >>> 29)) * 0xBF58476D1CE4E5B9L;
        int g = (int) (h >>> 59); // top 5 bits -> 0..31
        t *= t;
        return t * t * (GX[g] * x + GZ[g] * z);
    }

    /** 2D simplex noise, range about [-1, 1], feature size about 1 unit. */
    public static double simplex(long seed, double x, double z) {
        double s = (x + z) * F2;
        int i = fastFloor(x + s), j = fastFloor(z + s);
        double t = (i + j) * G2;
        double x0 = x - (i - t), z0 = z - (j - t);
        int i1 = x0 > z0 ? 1 : 0, j1 = 1 - i1;
        double x1 = x0 - i1 + G2, z1 = z0 - j1 + G2;
        double x2 = x0 - 1.0 + 2.0 * G2, z2 = z0 - 1.0 + 2.0 * G2;
        double n = corner(seed, i, j, x0, z0)
                 + corner(seed, i + i1, j + j1, x1, z1)
                 + corner(seed, i + 1, j + 1, x2, z2);
        return 70.0 * n;
    }

    /** Fractal sum of simplex octaves, normalised to about [-1, 1]. */
    public static double fbm(long seed, double x, double z, int octaves, double lacunarity, double gain) {
        double sum = 0, amp = 1, norm = 0;
        for (int o = 0; o < octaves; o++) {
            sum += amp * simplex(seed + o * 1013L, x, z);
            norm += amp;
            amp *= gain;
            x *= lacunarity;
            z *= lacunarity;
        }
        return sum / norm;
    }

    public static double fbm(long seed, double x, double z, int octaves) {
        return fbm(seed, x, z, octaves, 2.0, 0.5);
    }

    /** Ridged multifractal, range [0, 1]; sharp crests where the base noise crosses zero. */
    public static double ridged(long seed, double x, double z, int octaves) {
        double sum = 0, amp = 1, norm = 0, prev = 1;
        for (int o = 0; o < octaves; o++) {
            double r = 1.0 - Math.abs(simplex(seed + o * 7919L, x, z));
            r *= r;
            sum += amp * r * prev;
            norm += amp;
            prev = r;
            amp *= 0.5;
            x *= 2.0;
            z *= 2.0;
        }
        return sum / norm;
    }

    /**
     * Cellular (Voronoi) lookup: returns the hash of the nearest jittered
     * feature point. Used to pick one biome variant per large irregular patch.
     * One feature point per unit cell.
     */
    public static long cellId(long seed, double x, double z) {
        int ci = fastFloor(x), cj = fastFloor(z);
        double best = Double.MAX_VALUE;
        long bestId = 0;
        for (int dj = -1; dj <= 1; dj++) {
            for (int di = -1; di <= 1; di++) {
                long h = Hash.of(seed, ci + di, cj + dj);
                double px = ci + di + Hash.unit(h);
                double pz = cj + dj + Hash.unit(Hash.mix(h));
                double d = (px - x) * (px - x) + (pz - z) * (pz - z);
                if (d < best) { best = d; bestId = h; }
            }
        }
        return bestId;
    }

    /**
     * As cellId, but also the second nearest feature point: ids[0] = cellId's
     * answer, ids[1] = the next one. Returns the distance (in cell units)
     * from (x, z) to the border between their two cells. Only the 3 x 3
     * cells around are searched, so the second point is rarely not the true
     * second nearest; good enough for blending borders (WorldModel.climate).
     */
    public static double cellPair(long seed, double x, double z, long[] ids) {
        int ci = fastFloor(x), cj = fastFloor(z);
        double b1 = Double.MAX_VALUE, b2 = Double.MAX_VALUE, x1 = 0, z1 = 0, x2 = 0, z2 = 0;
        long i1 = 0, i2 = 0;
        for (int dj = -1; dj <= 1; dj++) {
            for (int di = -1; di <= 1; di++) {
                long h = Hash.of(seed, ci + di, cj + dj);
                double px = ci + di + Hash.unit(h);
                double pz = cj + dj + Hash.unit(Hash.mix(h));
                double d = (px - x) * (px - x) + (pz - z) * (pz - z);
                if (d < b1) {
                    b2 = b1; i2 = i1; x2 = x1; z2 = z1;
                    b1 = d; i1 = h; x1 = px; z1 = pz;
                } else if (d < b2) {
                    b2 = d; i2 = h; x2 = px; z2 = pz;
                }
            }
        }
        ids[0] = i1;
        ids[1] = i2;
        double sep = Math.sqrt((x2 - x1) * (x2 - x1) + (z2 - z1) * (z2 - z1));
        return sep > 0 ? (b2 - b1) / (2 * sep) : 0;
    }

    public static int fastFloor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    // ---- small math helpers shared by core -------------------------------

    public static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    /** 0 below e0, 1 above e1, smooth in between. Exactly 0 / 1 outside the interval. */
    public static double smoothstep(double e0, double e1, double v) {
        if (v <= e0) return 0;
        if (v >= e1) return 1;
        double t = (v - e0) / (e1 - e0);
        return t * t * (3.0 - 2.0 * t);
    }
}
