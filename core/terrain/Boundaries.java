package core.terrain;

import static core.util.Noise.smoothstep;

import core.util.Hash;
import core.util.Noise;

/**
 * Landforms of plate boundaries (TECTONICS-PLAN.md step 3): a pure function of
 * a Plates.Sample, so the macro grid (Continent), the region erosion and the
 * sea floor all read the same thing.
 *
 * WHICH SIDE GOES UNDER. Each side of a boundary is continental to a degree
 * (w, from its crust there). Ocean goes under continent; between two
 * continents or two oceans the plate with the higher rank (a hash of the
 * plate) overrides. o in [-1, 1] says how much this point's plate overrides;
 * the other side's o is the negative, so a profile P(x) over the signed
 * distance x (+ on the overriding side) is evaluated as
 * wo * P(d) + (1 - wo) * P(-d), continuous across the boundary.
 *
 * WHAT IS BUILT (game scale about 1 : 350 of Earth's: a plate ~14 km):
 *   converging, two continents: a collision belt over the suture, reaching
 *       further into the overriding plate, a plateau behind it when fast
 *       (Himalaya / Tibet), a foreland a little lower on the other side;
 *   converging, ocean under continent: a range set back from the coast
 *       (Andes), a trench offshore;
 *   converging, ocean under ocean: an island arc on the overriding side
 *       (Plates adds the islands to continentalness) and a trench;
 *   diverging: on land a rift valley with raised shoulders, at sea a
 *       mid-ocean ridge (shallower floor);
 *   sliding: a narrow fault valley;
 *   old sutures inside continents: low, worn ranges (Appalachians).
 */
final class Boundaries {
    private Boundaries() {}

    /** Converging belts: half-width (nodes at regionCells 512) and strength (uplift). */
    static final double BELT_WIDTH = 90, COLLISION_AMP = 1.1, ANDES_AMP = 0.95;
    /** Convergence (Plates.Sample.conv) at which belts, arcs and trenches are at full strength (about a third of boundaries converge faster). */
    static final double FULL_CONV = 0.5;
    /** Plateau behind fast collisions (uplift). */
    static final double PLATEAU_AMP = 0.38;
    /** Island arcs: continentalness added at the arc's crest. */
    static final double ARC_CONT = 1.7;
    /** Rifts: half-width of the floor (nodes), shoulder uplift. */
    static final double RIFT_W = 12, RIFT_SHOULDER = 0.35;
    /** Mid-ocean ridges: half-width (nodes), share of the depth they rise. */
    static final double RIDGE_W = 70, RIDGE_RISE = 0.45;
    /** Trenches: offset into the subducting plate and half-width (nodes). */
    static final double TRENCH_OFF = 6, TRENCH_W = 10;
    /** Old ranges (oldRange): sutures (wavelength 0.6 spacing) and shorter ridges (0.3): crest uplift and half-width in noise units. */
    static final double SUTURE_AMP = 1.45, SUTURE_W = 0.075, RIDGE_AMP = 0.8, RIDGE_LINE_W = 0.08;

    /** How continental crust c (Sample.crust + noise) is, 0 .. 1. */
    static double continental(double c) {
        return smoothstep(-0.5, 0.1, c);
    }

    private static double rank(long seed, long plate) {
        return Hash.unit(Hash.of(seed ^ 0x52414E4BL, plate));
    }

    /** How much this point's plate overrides the other, -1 .. 1 (the other side gets the negative). */
    static double overrides(long seed, Plates.Sample s) {
        double wa = continental(s.crust + s.noise), wb = continental(s.crustOther + s.noise);
        double pair = rank(seed, s.plate) > rank(seed, s.other) ? 1 : -1;
        double o = (wa - wb) + pair * (wa * wb + (1 - wa) * (1 - wb));
        return Math.max(-1, Math.min(1, o));
    }

    private static double bump(double x, double x0, double sigmaLo, double sigmaHi) {
        double q = (x - x0) / (x < x0 ? sigmaLo : sigmaHi);
        return StrictMath.exp(-q * q);
    }

    /** Convergent profile at signed distance x (+ on the overriding side): uplift added. */
    private static double converging(double x, double k, double cc, double w) {
        double col = COLLISION_AMP * bump(x, 0.15 * w, 0.45 * w, 0.9 * w)
            + PLATEAU_AMP * k * smoothstep(0.3 * w, 0.8 * w, x) * (1 - smoothstep(1.6 * w, 2.6 * w, x))
            - 0.04 * bump(x, -1.3 * w, 0.5 * w, 0.5 * w);
        double andes = ANDES_AMP * bump(x, 0.55 * w, 0.35 * w, 0.5 * w);
        return k * (cc * col + (1 - cc) * andes);
    }

    /** Uplift of land at global node (gi, gj) whose sample is s and continentalness cont (as Continent.macroUplift had it). */
    static double uplift(long seed, Plates p, Plates.Sample s, double cont, double gi, double gj) {
        double scale = p.sp / Plates.SPACING;
        double inland = smoothstep(0.0, 0.5, cont);
        double u = 0.06 + 0.09 * inland + 0.12 * Math.max(0, Noise.fbm(seed + 21, gi * 9.0 / 512, gj * 9.0 / 512, 4));
        double d = s.boundary;
        double wo = 0.5 + 0.5 * overrides(seed, s);
        if (s.conv > 0) {
            double k = Math.min(1.0, s.conv / FULL_CONV);
            double cc = continental(s.crust + s.noise) * continental(s.crustOther + s.noise);
            double w = BELT_WIDTH * scale * (0.6 + 0.8 * k);
            double vary = 0.7 + 0.3 * Noise.fbm(seed + 22, gi / 40.0, gj / 40.0, 2);
            u += vary * (wo * converging(d, k, cc, w) + (1 - wo) * converging(-d, k, cc, w));
        } else {
            double k = Math.min(1.0, -s.conv), wr = RIFT_W * scale * (0.7 + 0.6 * k);
            u *= 1.0 - 0.75 * k * StrictMath.exp(-(d / wr) * (d / wr));
            double q = (d - 1.8 * wr) / (0.8 * wr);
            u += RIFT_SHOULDER * k * StrictMath.exp(-q * q);
        }
        // Sliding: a fault valley along the boundary.
        double a = Math.abs(s.conv), sh = Math.abs(s.shear);
        double tr = smoothstep(0.5, 1.0, sh / (a + sh + 1e-9)) * Math.min(1.0, sh);
        if (tr > 0) u *= 1.0 - 0.45 * tr * StrictMath.exp(-(d / 4.0) * (d / 4.0));
        // Old ranges inside the plates: belts of earlier collisions (sutures),
        // worn but still mountains (Urals, Appalachians, Scandes), and shorter
        // younger ridges between them; the zero lines of two warped noises,
        // broken into stretches. (Before 2026-12-03 only low worn sutures: plate
        // worlds had about a seventh of the old continents' mountain land; the
        // user: "almost no mountain ranges ... far too much boring flat ground".)
        double inner = smoothstep(0.02, 0.35, cont);
        u += inner * (oldRange(seed, p, gi, gj, 401, 0.6, SUTURE_AMP, SUTURE_W) + oldRange(seed, p, gi, gj, 421, 0.3, RIDGE_AMP, RIDGE_LINE_W));
        return Math.max(0.03, u) * (0.55 + 0.45 * smoothstep(-0.02, 0.14, cont));
    }

    /**
     * One family of old ranges: crests where a warped noise of wavelength
     * wave plate spacings crosses zero, about width (in noise units) to
     * each side, kept in stretches by a second noise; amp at the crest (varied).
     */
    private static double oldRange(long seed, Plates p, double gi, double gj, int salt, double wave, double amp, double width) {
        double f = 1.0 / (wave * p.sp);
        double wi = gi + 0.12 * wave * p.sp * Noise.fbm(seed + salt + 1, gi * f * 3, gj * f * 3, 2);
        double wj = gj + 0.12 * wave * p.sp * Noise.fbm(seed + salt + 2, gi * f * 3, gj * f * 3, 2);
        double v = Noise.fbm(seed + salt, wi * f, wj * f, 3) / width;
        double crest = StrictMath.exp(-v * v);
        if (crest < 0.005) return 0;
        double stretch = smoothstep(-0.15, 0.2, Noise.fbm(seed + salt + 3, gi * f * 1.5, gj * f * 1.5, 2));
        return amp * crest * stretch * (0.6 + 0.4 * Noise.fbm(seed + salt + 4, gi / 30.0, gj / 30.0, 2));
    }

    /** Island arcs: continentalness to add (before Plates' steepening), at sample s whose noise is set. */
    static double arc(long seed, Plates p, Plates.Sample s, double gi, double gj) {
        if (s.conv <= 0) return 0;
        double oo = (1 - continental(s.crust + s.noise)) * (1 - continental(s.crustOther + s.noise));
        if (oo <= 0.01) return 0;
        double k = Math.min(1.0, s.conv / FULL_CONV), scale = p.sp / Plates.SPACING;
        double w = BELT_WIDTH * scale * (0.6 + 0.8 * k), wo = 0.5 + 0.5 * overrides(seed, s);
        double x0 = 0.5 * w, sg = 0.16 * w;
        double crest = wo * bump(s.boundary, x0, sg, sg) + (1 - wo) * bump(-s.boundary, x0, sg, sg);
        if (crest < 0.01) return 0;
        double spots = smoothstep(0.05, 0.4, Noise.fbm(seed + 410, gi / 45.0, gj / 45.0, 3));
        return ARC_CONT * k * oo * crest * spots;
    }

    /** Sea floor at sample s, from the plain floor (base blocks, negative): ridges shallower, trenches deeper. */
    static double seaFloor(long seed, Plates p, Plates.Sample s, double floor, double deepest) {
        double scale = p.sp / Plates.SPACING, d = s.boundary;
        if (s.conv < 0) {
            double k = Math.min(1.0, -s.conv), q = d / (RIDGE_W * scale);
            return floor * (1.0 - RIDGE_RISE * k * StrictMath.exp(-q * q));
        }
        double k = Math.min(1.0, s.conv / FULL_CONV);
        double ocean = 1 - Math.min(continental(s.crust + s.noise), continental(s.crustOther + s.noise));
        double wo = 0.5 + 0.5 * overrides(seed, s);
        double off = TRENCH_OFF * scale, w = TRENCH_W * scale;
        // Signed x = d on the overriding side, -d on the other; the trench lies at x = -off, in the subducting plate.
        double t = k * ocean * (wo * bump(d, -off, w, w) + (1 - wo) * bump(-d, -off, w, w));
        return floor + (Math.min(floor, deepest) - floor) * t;
    }
}
