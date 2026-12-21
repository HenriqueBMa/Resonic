package core.terrain;

import static core.util.Noise.smoothstep;

import core.util.Hash;
import core.util.Noise;

/**
 * Tectonic plates (TECTONICS-PLAN.md, step 1): a pure function of the seed and
 * a GLOBAL node position, independent of regions. It tells, for any point:
 * its plate, the nearest plate boundary (distance, normal), how the two plates
 * move against each other there (converging, diverging, sliding), and the
 * continental crust, from which continentalness follows.
 *
 * PLATES. A power diagram (Voronoi with a weight per seed, so plates differ a
 * lot in size) of seeds jittered on a grid SPACING nodes wide, read through a
 * two-scale warp so the boundaries are ragged lines, not straight ones.
 *
 * MOTION. Each plate moves with a velocity of its own plus a slow turn about
 * its seed, so the motion varies along a boundary (real plates rotate about
 * an Euler pole). Relative motion projected on the boundary normal gives the
 * convergence (positive: the plates close in), along it the shear.
 *
 * CRUST. A plate carries continental crust as 0-3 cratons near its seed, each
 * a warped disc. A point belongs to its own plate's crust only, so crust ends
 * at plate boundaries: where two crusted plates converge they meet and are one
 * continent (a collision belt along the seam, step 3); where they diverge, the
 * crust is pulled back from the boundary by OCEAN_OPEN x divergence, so a young
 * ocean (or, when slow, a rift) separates them.
 *
 * Units: nodes (16 x xzScale blocks). Lengths scale with regionCells / 512,
 * as the old continents did ("larger region_cells = bigger continents").
 */
public final class Plates {
    /** Mean distance between plate seeds, nodes at regionCells 512 (about 14 400 blocks at xz scale 1). */
    static final double SPACING = 900;
    /** Share of the spacing a seed is jittered by inside its grid cell. */
    static final double JITTER = 0.9;
    /** Largest power-diagram weight, as a share of the spacing (squared): big plates. */
    static final double WEIGHT_MAX = 0.42;
    /** Boundary warp: large (amplitude, wavelength) and small, shares of the spacing. */
    static final double WARP_A = 0.16, WARP_L = 0.7, WARP2_A = 0.035, WARP2_L = 0.12;
    /** Craton centre within this share of the spacing from the seed; radius range. */
    static final double CRATON_OFF = 0.30, CRATON_R_MIN = 0.13, CRATON_R_MAX = 0.30;
    /** Crust outline warp, shares of the spacing. */
    static final double CRUST_WARP_A = 0.11, CRUST_WARP_L = 0.35;
    /** How far (share of spacing, at full divergence) crust is pulled back from a diverging boundary. */
    static final double OCEAN_OPEN = 0.12;

    final long seed;
    final double sp;

    public Plates(long seed, int regionCells) {
        this.seed = seed;
        this.sp = SPACING * regionCells / 512.0;
    }

    /** What sample() returns; reusable. */
    public static final class Sample {
        /** This point's plate and the nearest other plate (cell keys). */
        public long plate, other;
        /** Distance to the boundary with `other`, nodes. */
        public double boundary;
        /** Unit normal of that boundary, pointing from this plate into the other. */
        public double nx, nz;
        /** Relative motion across the boundary (+ = closing) and along it, about -2..2. */
        public double conv, shear;
        /** Crust of this plate and of the other plate at this point (> 0 continental). */
        public double crust, crustOther;
        /** The shared crust noise here (Boundaries: crust + noise says how continental each side is). */
        public double noise;
        /** Continentalness: > 0 land, about 1 deep inland, down to -1.5 at sea. */
        public double cont;

        /** 0 transform, 1 converging, -1 diverging (by the larger share of the motion). */
        public int kind() {
            double a = Math.abs(conv), s = Math.abs(shear);
            if (a < 0.6 * s) return 0;
            return conv > 0 ? 1 : -1;
        }
    }

    private static long key(long cx, long cz) {
        return (cx << 32) ^ (cz & 0xffffffffL);
    }

    private long cellHash(long cx, long cz) {
        return Hash.of(seed ^ 0x504C41544553L, cx, cz);
    }

    private double seedX(long cx, long h) { return (cx + 0.5 + JITTER * (Hash.unit(h) - 0.5)) * sp; }
    private double seedZ(long cz, long h) { return (cz + 0.5 + JITTER * (Hash.unit(Hash.mix(h)) - 0.5)) * sp; }
    private double weight(long h) {
        double u = Hash.unit(Hash.mix(h + 1));
        return u * u * WEIGHT_MAX * WEIGHT_MAX * sp * sp;
    }

    /** Velocity of the plate of cell (cx, cz) at point (x, z) (warped coordinates). */
    private double velX(long h, double sx, double sz, double x, double z) {
        double a = 2 * Math.PI * Hash.unit(Hash.mix(h + 2)), sp0 = 0.25 + 0.75 * Hash.unit(Hash.mix(h + 3));
        double w = 1.2 * (Hash.unit(Hash.mix(h + 4)) - 0.5);
        return sp0 * StrictMath.cos(a) - w * (z - sz) / sp;
    }

    private double velZ(long h, double sx, double sz, double x, double z) {
        double a = 2 * Math.PI * Hash.unit(Hash.mix(h + 2)), sp0 = 0.25 + 0.75 * Hash.unit(Hash.mix(h + 3));
        double w = 1.2 * (Hash.unit(Hash.mix(h + 4)) - 0.5);
        return sp0 * StrictMath.sin(a) + w * (x - sx) / sp;
    }

    /** Crust of the plate of cell (cx, cz) at the (unwarped) global node point (gi, gj): max over its cratons, -1.5 if none. */
    private double crustOf(long cx, long cz, long h, double gi, double gj) {
        // The plate's own level: oceanic plates far below, mixed ones a little
        // below (their land only where the shared noise is high), continental
        // ones above. The noise is the same field for every plate, so where two
        // crusted plates meet the land runs on across the boundary.
        double u = Hash.unit(Hash.mix(h + 5)), v = Hash.unit(Hash.mix(h + 6)), level;
        if (u < OCEANIC) level = -1.3;
        else if (u < OCEANIC + MIXED) level = MIXED_LO + (MIXED_HI - MIXED_LO) * v;
        else level = CONT_LO + (CONT_HI - CONT_LO) * v;
        double c = level;
        // Cratons: old cores that make sure crusted plates have a solid heart.
        if (u >= OCEANIC) {
            double f = 1.0 / (CRUST_WARP_L * sp);
            double wi = gi + CRUST_WARP_A * sp * Noise.fbm(seed + 301, gi * f, gj * f, 3);
            double wj = gj + CRUST_WARP_A * sp * Noise.fbm(seed + 302, gi * f, gj * f, 3);
            double sx = seedX(cx, h), sz = seedZ(cz, h);
            int count = 1 + (int) (3 * Hash.unit(Hash.mix(h + 7)));
            for (int k = 0; k < count; k++) {
                long hk = Hash.of(h, 0x4352544EL, k);
                double a = 2 * Math.PI * Hash.unit(hk), d = CRATON_OFF * sp * Math.sqrt(Hash.unit(Hash.mix(hk)));
                double r = (CRATON_R_MIN + (CRATON_R_MAX - CRATON_R_MIN) * Hash.unit(Hash.mix(hk + 1))) * sp;
                double e = Math.hypot(wi - sx - StrictMath.cos(a) * d, wj - sz - StrictMath.sin(a) * d) / r;
                if (e < 1) c += CRATON_LIFT * (1 - e * e);
            }
        }
        return c;
    }

    /** The shared crust noise at (gi, gj): the same for every plate, so land runs on across boundaries. */
    private double crustNoise(double gi, double gj) {
        double f = 1.0 / (CRUST_WARP_L * sp);
        double wi = gi + CRUST_WARP_A * sp * Noise.fbm(seed + 303, gi * f, gj * f, 3);
        double wj = gj + CRUST_WARP_A * sp * Noise.fbm(seed + 304, gi * f, gj * f, 3);
        double g = 1.0 / (CRUST_L * sp);
        return CRUST_AMP * Noise.fbm(seed + 320, wi * g, wj * g, 3);
    }

    /** Plate levels blend over this share of the spacing on each side of a boundary. */
    static final double BLEND = 0.22;
    /** Below 0, continentalness falls this much faster (narrow shelves, deep ocean); above, this factor. */
    static final double OCEAN_STEEP = 2.2, LAND_GAIN = 1.4;

    /** Shares of oceanic and mixed plates (the rest continental), and their crust levels. */
    static final double OCEANIC = 0.45, MIXED = 0.15, MIXED_LO = -0.65, MIXED_HI = -0.4, CONT_LO = 0.0, CONT_HI = 0.35;
    /** Shared crust noise: amplitude and wavelength (share of spacing); craton lift. */
    static final double CRUST_AMP = 0.9, CRUST_L = 0.45, CRATON_LIFT = 0.45;

    /** Coastline noise (bays, headlands, islets), as RegionLayout.coastNoise for a region of 512 nodes. */
    double coastNoise(double gi, double gj) {
        double m = sp * 512.0 / SPACING;
        return 0.24 * Noise.fbm(seed + 13, gi * 5.0 / m, gj * 5.0 / m, 3)
             + 0.10 * Noise.fbm(seed + 15, gi * 22.0 / m, gj * 22.0 / m, 4);
    }

    /** Velocity (x, z) of the plate with key plate (Sample.plate) at its own seed point. */
    public double[] velocity(long plate) {
        long cx = plate >> 32, cz = (int) plate;
        long h = cellHash(cx, cz);
        double sx = seedX(cx, h), sz = seedZ(cz, h);
        return new double[] {velX(h, sx, sz, sx, sz), velZ(h, sx, sz, sx, sz)};
    }

    /** Everything about the global node point (gi, gj). */
    public Sample sample(double gi, double gj, Sample out) {
        if (out == null) out = new Sample();
        double f1 = 1.0 / (WARP_L * sp), f2 = 1.0 / (WARP2_L * sp);
        double x = gi + WARP_A * sp * Noise.fbm(seed + 311, gi * f1, gj * f1, 3) + WARP2_A * sp * Noise.fbm(seed + 313, gi * f2, gj * f2, 2);
        double z = gj + WARP_A * sp * Noise.fbm(seed + 312, gi * f1, gj * f1, 3) + WARP2_A * sp * Noise.fbm(seed + 314, gi * f2, gj * f2, 2);
        long fx = (long) Math.floor(x / sp), fz = (long) Math.floor(z / sp);
        double d1 = Double.MAX_VALUE, d2 = Double.MAX_VALUE;
        long c1x = 0, c1z = 0, c2x = 0, c2z = 0, h1 = 0, h2 = 0;
        double s1x = 0, s1z = 0, s2x = 0, s2z = 0;
        for (long cz = fz - 2; cz <= fz + 2; cz++) {
            for (long cx = fx - 2; cx <= fx + 2; cx++) {
                long h = cellHash(cx, cz);
                double sx = seedX(cx, h), sz = seedZ(cz, h);
                double d = (x - sx) * (x - sx) + (z - sz) * (z - sz) - weight(h);
                if (d < d1) {
                    d2 = d1; c2x = c1x; c2z = c1z; h2 = h1; s2x = s1x; s2z = s1z;
                    d1 = d; c1x = cx; c1z = cz; h1 = h; s1x = sx; s1z = sz;
                } else if (d < d2) {
                    d2 = d; c2x = cx; c2z = cz; h2 = h; s2x = sx; s2z = sz;
                }
            }
        }
        double ex = s2x - s1x, ez = s2z - s1z, el = Math.hypot(ex, ez);
        out.plate = key(c1x, c1z);
        out.other = key(c2x, c2z);
        out.boundary = (d2 - d1) / (2 * el);
        out.nx = ex / el;
        out.nz = ez / el;
        double rx = velX(h1, s1x, s1z, x, z) - velX(h2, s2x, s2z, x, z);
        double rz = velZ(h1, s1x, s1z, x, z) - velZ(h2, s2x, s2z, x, z);
        out.conv = rx * out.nx + rz * out.nz;
        out.shear = -rx * out.nz + rz * out.nx;
        out.crust = crustOf(c1x, c1z, h1, gi, gj);
        out.crustOther = crustOf(c2x, c2z, h2, gi, gj);

        double other = 0.5 * (1.0 - smoothstep(0.0, BLEND * sp, out.boundary));
        out.noise = crustNoise(gi, gj);
        double c = out.crust + other * (out.crustOther - out.crust) + out.noise;
        c += Boundaries.arc(seed, this, out, gi, gj);              // island arcs where ocean goes under ocean
        // Diverging: the crust is pulled back from the boundary, an ocean opens
        // (wider the faster they part).
        if (out.conv < 0) {
            double open = OCEAN_OPEN * sp * Math.min(1.0, -out.conv);
            if (open > 1) c -= 1.6 * (1.0 - smoothstep(0.0, open, out.boundary)) * smoothstep(0.0, 0.5, -out.conv);
        }
        c += coastNoise(gi, gj);
        c = c < 0 ? OCEAN_STEEP * c : LAND_GAIN * c;
        out.cont = Math.max(-1.5, c);
        return out;
    }
}
