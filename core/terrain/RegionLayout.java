package core.terrain;

import static core.util.Noise.smoothstep;

import core.util.Hash;
import core.util.Noise;

/**
 * The large-scale plan of one region: where land is, where mountain ranges and
 * plateaus are. Pure function of (seed, regionX, regionZ, regionCells).
 *
 * All coordinates here are LOCAL NODE coordinates: 0..n along each side.
 *
 * LAND. Land is a union of "lobes" (discs with a noisy, warped outline). Three
 * region types give variety:
 *   CONTINENT   one landmass made of a main lobe plus 2-4 overlapping lobes
 *               (so it is not round), with offshore islands;
 *   TWIN        two medium landmasses, each of 2-3 lobes, plus islands;
 *   ARCHIPELAGO 9-16 islands of mixed size.
 * Coastline noise then cuts bays and splits off further small islands.
 *
 * THE BORDER RULE (what makes regions independent). Every lobe lies within
 * 0.41 n of the region centre, and continentalness is multiplied down to a
 * constant negative value in the outer 3 % of the region. So the outermost
 * nodes are always deep sea whose height comes from {@link #oceanFloorBase},
 * a function of GLOBAL node coordinates that neighbouring regions share.
 */
final class RegionLayout {
    static final int CONTINENT = 0, TWIN = 1, ARCHIPELAGO = 2;

    /** Fraction of the region side that is forced to open sea along each border. */
    static final double BORDER_SEA = 0.03;
    /** Continentalness regains full strength this far from the border. */
    static final double BORDER_FADE_END = 0.07;

    final int n, rx, rz;
    final long seed, rseed;
    final int type;

    private final double[] lobeX = new double[96], lobeZ = new double[96], lobeR = new double[96];
    private int lobes;
    /** Gulfs: discs cut out of the land (continentalness lowered by gulfS at their centre, 0 at their rim). */
    private final double[] gulfX = new double[8], gulfZ = new double[8], gulfR = new double[8], gulfS = new double[8];
    private int gulfs;
    /** This region's large outline warp (amplitude, nodes) and coastline roughness (factor on coastNoise). */
    private double bigWarp, rough = 1.0;
    /** Mountain ranges: poly-lines with a Gaussian cross-section. */
    private final double[][] rangeX = new double[12][], rangeZ = new double[12][];
    private final double[] rangeWidth = new double[12], rangeAmp = new double[12];
    private int ranges;
    final double[] platX = new double[4], platZ = new double[4], platR = new double[4], platLevel = new double[4];
    int plateaus;
    /** Unit vector the prevailing wind blows TOWARDS. */
    final double windX, windZ;

    private long counter;

    /**
     * Size unit for everything in the plan: n for the default world. For the
     * ISLAND and ARCHIPELAGO land types it is smaller, which shrinks the whole
     * plan (lobes, ranges, plateaus, coastline noise) towards the region centre.
     * A smaller plan always satisfies the border rule.
     */
    private final double m;
    /** No lobe of a landmass reaches further than this from the region centre (nodes). */
    private final double limit;
    /** sqrt(m / n): small features are divided by this so they shrink less than the plan. */
    private final double isl;

    /**
     * @param landType  WorldSettings.LAND_*
     * @param landNodes wanted land diameter in nodes (ISLAND / ARCHIPELAGO only)
     */
    /**
     * Plate worlds (WorldSettings.plateContinents): no lobes, ranges, plateaus or
     * mushroom islands of its own; continentalness, coastline and uplift come
     * from the global plate field (PlateWorld), so they run on across borders.
     */
    RegionLayout(long seed, int rx, int rz, int n, PlateWorld pw) {
        this.pw = pw;
        this.seed = seed;
        this.rx = rx;
        this.rz = rz;
        this.n = n;
        this.rseed = Hash.of(seed, rx, rz, 0xC0FFEEL);
        this.type = CONTINENT;
        this.m = n;
        this.limit = 0.41 * n;
        this.isl = 1.0;
        double windAngle = windAngle(seed, rx, rz);
        windX = StrictMath.cos(windAngle);
        windZ = StrictMath.sin(windAngle);
        // Mushroom islands back in plate worlds (the user, 2026-12-04: "put back in mushroom
        // fields"; WorldSettings.plateMushroomIslands). The border rule keeps each island 46+
        // nodes inside its region, past the border cross-fade (PlateWorld.BLEND) and the halo
        // ring, so only this region's ground has it and its neighbours need not know.
        if (pw.s.plateMushroomIslands) mushroomIslands();
    }

    /** The plate world, or null for region-made continents. */
    final PlateWorld pw;

    RegionLayout(long seed, int rx, int rz, int n, int landType, double landNodes, boolean smallPlateaus) {
        this.pw = null;
        this.smallPlateaus = smallPlateaus;
        this.seed = seed;
        this.rx = rx;
        this.rz = rz;
        this.n = n;
        this.rseed = Hash.of(seed, rx, rz, 0xC0FFEEL);
        double pick = rnd(0, 1);
        if (landType == WorldSettings.LAND_ISLAND || landType == WorldSettings.LAND_ARCHIPELAGO) {
            this.type = landType == WorldSettings.LAND_ISLAND ? CONTINENT : ARCHIPELAGO;
            // The plan (which spans about 0.9 of its size unit) is shrunk so that
            // it spans landNodes, and lobes are kept inside that circle.
            this.m = n * Math.max(0.08, Math.min(1.0, landNodes / (0.9 * n)));
            this.limit = Math.min(0.41 * n, 0.5 * m * 0.9);
        } else {
            // The region around the world origin always has a continent, so spawn is on land.
            this.type = (rx == 0 && rz == 0) ? CONTINENT : pick < 0.55 ? CONTINENT : pick < 0.80 ? TWIN : ARCHIPELAGO;
            this.m = n;
            this.limit = 0.41 * n;   // the border rule
        }
        // Small islands keep relatively larger islets, or they would vanish below node size.
        this.isl = Math.sqrt(m / n);
        double cx = 0.5 * n, cz = 0.5 * n;
        // The draw is kept (unused) so every draw after it, which shapes the
        // land, stays as it was.
        rnd(0, 2 * Math.PI);
        double windAngle = windAngle(seed, rx, rz);
        windX = StrictMath.cos(windAngle);
        windZ = StrictMath.sin(windAngle);

        // Shape variety (2026-11-20, the user: "the continent always looks like a
        // cookie with very small crumbs around it ... less repetitive and
        // chaotic and random"): a second, larger outline warp whose strength
        // differs per region, a coastline roughness per region, peninsulas
        // (arms of shrinking lobes), gulfs cut out of the land, and islands in
        // curved chains and scattered at mixed sizes instead of a ring of
        // crumbs. Everything still keeps to the border rule (lobes within
        // `limit`; the large warp fades out near the border).
        bigWarp = rnd(0.07, 0.19) * m;
        rough = rnd(0.75, 1.45);
        if (type == CONTINENT) {
            boolean origin = rx == 0 && rz == 0;
            double off = origin ? 0.02 : 0.06;
            double r0 = rnd(0.24, 0.31) * m;
            landmass(cx + rnd(-off, off) * m, cz + rnd(-off, off) * m, r0, 3 + (int) rnd(0, 4), 2 + (int) rnd(0, 2));
            double mx = lobeX[0], mz = lobeZ[0];
            int arms = 2 + (int) rnd(0, 4);
            for (int k = 0; k < arms; k++) arm(mx, mz, r0, rnd(0.7, 1.0) * r0, 0.24 * r0, 3 + (int) rnd(0, 4));
            int gs = (int) rnd(0, 4);
            for (int k = 0; k < gs; k++) gulf(mx, mz, r0);
            if (rnd(0, 1) < 0.35) {                                             // a big island or second land off the coast
                double a = rnd(0, 2 * Math.PI), d = rnd(1.05, 1.35) * r0;
                landmass(mx + StrictMath.cos(a) * d, mz + StrictMath.sin(a) * d, rnd(0.25, 0.45) * r0, 1 + (int) rnd(0, 2), (int) rnd(0, 2));
            }
            int chains = 1 + (int) rnd(0, 3);
            for (int k = 0; k < chains; k++) chain(mx, mz, r0);
            scattered(2 + (int) rnd(0, 6), 0.012 / isl, 0.06 / isl);
            int np = (int) rnd(0, 3);
            for (int k = 0; k < np; k++) plateau(lobeX[0], lobeZ[0], lobeR[0]);
        } else if (type == TWIN) {
            double a = rnd(0, 2 * Math.PI), dx = StrictMath.cos(a), dz = StrictMath.sin(a);
            for (int side = 0; side < 2; side++) {
                double sgn = side == 0 ? 1 : -1, r0 = rnd(0.13, 0.19) * n;
                double x = cx + sgn * dx * 0.21 * n, z = cz + sgn * dz * 0.21 * n;
                int first = lobes;
                landmass(x, z, r0, 1 + (int) rnd(0, 3), 1);
                int arms = (int) rnd(0, 3);
                for (int k = 0; k < arms; k++) arm(x, z, r0, rnd(0.7, 1.0) * r0, 0.2 * r0, 2 + (int) rnd(0, 3));
                if (rnd(0, 1) < 0.5) gulf(x, z, r0);
                if (rnd(0, 1) < 0.5) plateau(lobeX[first], lobeZ[first], lobeR[first]);
            }
            if (rnd(0, 1) < 0.6) chain(cx, cz, 0.15 * n);
            scattered(2 + (int) rnd(0, 4), 0.012, 0.05);
        } else {
            int count = 9 + (int) rnd(0, 8);
            for (int k = 0; k < count; k++) {
                double a = rnd(0, 2 * Math.PI), d = rnd(0.03, 0.39) * m, r = rnd(0.025, 0.085) * m / isl;
                // A shrunk archipelago keeps its islands inside the wanted circle.
                if (m < n) r = Math.max(0.3 * r, Math.min(r, limit - d));
                double x = cx + StrictMath.cos(a) * d, z = cz + StrictMath.sin(a) * d;
                addLobe(x, z, r);
                // Bigger islands get a central peak (volcano-like).
                if (r > 0.035 * m / isl && ranges < rangeX.length) {
                    rangeX[ranges] = new double[] {x, x + 0.01};
                    rangeZ[ranges] = new double[] {z, z};
                    rangeWidth[ranges] = r * 0.4;
                    rangeAmp[ranges++] = rnd(0.5, 0.9);
                }
            }
        }
        mushroomIslands();
    }

    // ------------------------------------------------------------------------
    // Mushroom islands
    // ------------------------------------------------------------------------

    /**
     * Mushroom islands (the user, 2026-11-20: "add mushroom islands off coast
     * >200 meters out, give them random features as they dont need to look like
     * any real life counterpart ... guarantee they are a separate thing and
     * mushroom islands"). With MUSH_CHANCE a region gets 1-2, radius MUSH_R_MIN
     * .. MUSH_R_MAX nodes, each where the island and a ring MUSH_CLEAR nodes
     * (224 blocks at xz scale 1) round it are all sea: never joined to other
     * land. Their ground is not eroded land but a shape of their own
     * (mushroomShape, RegionGenerator step 4), their biome mushroom fields
     * (WorldModel: continentalness below vanilla's -1.05).
     */
    static final double MUSH_CHANCE = 0.7, MUSH_R_MIN = 5, MUSH_R_MAX = 12, MUSH_CLEAR = 14;
    private final double[] mushX = new double[2], mushZ = new double[2], mushR = new double[2];
    private final long[] mushSeed = new long[2];
    private int mushrooms;

    private void mushroomIslands() {
        if (rnd(0, 1) >= MUSH_CHANCE) return;
        int want = 1 + (int) rnd(0, 2);
        double cx = 0.5 * n, cz = 0.5 * n;
        for (int t = 0; t < 60 && mushrooms < want; t++) {
            double a = rnd(0, 2 * Math.PI), d = rnd(0.1, 0.4) * n, r = rnd(MUSH_R_MIN, MUSH_R_MAX);
            double x = cx + StrictMath.cos(a) * d, z = cz + StrictMath.sin(a) * d;
            if (d + r > 0.41 * n) continue;                                        // the border rule
            boolean clear = continentalness(x, z) < -0.3;
            for (int q = 0; q < 24 && clear; q++) {
                double th = q * Math.PI / 12;
                for (double rr : new double[] {0.5 * r, r, r + 0.5 * MUSH_CLEAR, r + MUSH_CLEAR}) {
                    if (continentalness(x + StrictMath.cos(th) * rr, z + StrictMath.sin(th) * rr) >= -0.05) { clear = false; break; }
                }
            }
            if (!clear) continue;
            mushX[mushrooms] = x;
            mushZ[mushrooms] = z;
            mushR[mushrooms] = r;
            mushSeed[mushrooms++] = Hash.of(rseed, 0x4D555348L, mushrooms);
            // Not a lobe: lobes are read through the outline warp (up to ~100
            // nodes), which moved the island's land off its own shape and biome
            // mask. continentalness adds the island unwarped.
        }
    }

    /** 0..1: how much of a mushroom island (i, j) lies on: 1 at its centre, 0 from its radius out. */
    double mushroomMask(double i, double j) {
        double m = 0;
        for (int k = 0; k < mushrooms; k++) m = Math.max(m, 1.0 - Math.hypot(i - mushX[k], j - mushZ[k]) / mushR[k]);
        return m;
    }

    /**
     * The ground of a mushroom island at (i, j) (base blocks), or NaN off them.
     * Each island picks one of four shapes by its seed, sized and turned at
     * random, with a rim sloping into the sea and a rough noise on top:
     * stepped terraces, a cluster of tall spires, a crater ring (its hollow
     * fills as a lake), or a star of radial ridges.
     */
    double mushroomShape(double i, double j) {
        for (int k = 0; k < mushrooms; k++) {
            double dx = i - mushX[k], dz = j - mushZ[k], q = Math.hypot(dx, dz) / mushR[k];
            if (q >= 1.05) continue;
            long h = mushSeed[k];
            double u1 = Hash.unit(h), u2 = Hash.unit(Hash.mix(h)), u3 = Hash.unit(Hash.mix(h + 1)), u4 = Hash.unit(Hash.mix(h + 2));
            double gx = (double) rx * n + i, gz = (double) rz * n + j;
            double rim = 1.5 + 5.0 * (1.0 - smoothstep(0.7, 1.0, q));                // beach rim into the sea
            double top = 22 + 40 * u2, th = Math.atan2(dz, dx), v;
            switch ((int) (u1 * 4)) {
                case 0 -> {                                                          // terraces
                    double step = 4 + 5 * u3, dome = top * (1 - q * q);
                    v = Math.floor(dome / step) * step;
                }
                case 1 -> {                                                          // spires
                    v = 0.25 * top * (1 - q * q);
                    int spires = 3 + (int) (u3 * 6);
                    for (int s = 0; s < spires; s++) {
                        long hs = Hash.of(h, s);
                        double a = 6.283 * Hash.unit(hs), rr = 0.65 * mushR[k] * Math.sqrt(Hash.unit(Hash.mix(hs)));
                        double sx = mushX[k] + Math.cos(a) * rr, sz = mushZ[k] + Math.sin(a) * rr;
                        double w = 0.8 + 1.2 * Hash.unit(Hash.mix(hs + 1)), amp = top * (0.7 + 0.9 * Hash.unit(Hash.mix(hs + 2)));
                        double e = Math.hypot(i - sx, j - sz) / w;
                        v = Math.max(v, amp * Math.exp(-e * e * e));
                    }
                }
                case 2 -> {                                                          // crater ring round a lake
                    double ring = 0.45 + 0.2 * u3, wdt = 0.16 + 0.1 * u4;
                    double e = (q - ring) / wdt;
                    v = top * Math.exp(-e * e) + (q < ring ? 1.5 : 0);
                }
                default -> {                                                         // star of ridges
                    int arms = 3 + (int) (u3 * 5);
                    double c = Math.pow(0.5 + 0.5 * Math.cos(arms * th + 6.283 * u4), 3);
                    v = top * (1 - q) * (0.25 + 0.75 * c);
                }
            }
            v += 3.0 * Noise.fbm(seed + 91 + k, gx / 3.0, gz / 3.0, 2);
            return rim + Math.max(0, v) * (1.0 - smoothstep(0.8, 1.0, q));
        }
        return Double.NaN;
    }

    /** Deterministic sequence, used only inside the constructor (single-threaded, fixed call order). */
    /**
     * Prevailing wind direction of region (rx, rz) (radians, the direction it
     * blows towards): one direction for the whole world from the seed, turned
     * by up to WIND_DRIFT either way by a noise that changes over about
     * WIND_DRIFT_REGIONS regions, so neighbouring continents face almost the
     * same wind (the user, 2026-11-21: wind "seems random from continent to
     * continent"; it was drawn at random per region). Global: depends on
     * nothing but the seed and the region.
     */
    static double windAngle(long seed, int rx, int rz) {
        double base = 2 * Math.PI * Hash.unit(Hash.of(seed, 0x57494E44L));
        return base + WIND_DRIFT * Noise.simplex(seed ^ 0x57445246L, rx / WIND_DRIFT_REGIONS, rz / WIND_DRIFT_REGIONS);
    }

    /** Largest turn of the wind away from the world's direction (radians, about 30 degrees), and over how many regions it changes. */
    static final double WIND_DRIFT = 0.5, WIND_DRIFT_REGIONS = 12.0;

    private double rnd(double lo, double hi) {
        return Hash.range(Hash.of(rseed, counter++), lo, hi);
    }

    private void addLobe(double x, double z, double r) {
        // A lobe placed beyond `limit` comes with r <= 0 (r = min(r, limit - its
        // distance)): skipped. A negative radius made a whole region land.
        if (r > 0 && lobes < lobeX.length) {
            lobeX[lobes] = x;
            lobeZ[lobes] = z;
            lobeR[lobes++] = r;
        }
    }

    private void landmass(double x, double z, double r0, int extraLobes, int rangeCount) {
        double cx = 0.5 * n, cz = 0.5 * n;
        // Border rule: no lobe may reach beyond `limit` (0.41 n by default) from the region centre.
        r0 = Math.min(r0, limit - Math.sqrt((x - cx) * (x - cx) + (z - cz) * (z - cz)));
        if (r0 < 0.02 * m) return;                                             // no room inside the border rule
        addLobe(x, z, r0);
        for (int k = 0; k < extraLobes; k++) {
            double a = rnd(0, 2 * Math.PI), d = rnd(0.6, 1.05) * r0, r = rnd(0.45, 0.75) * r0;
            double lx = x + StrictMath.cos(a) * d, lz = z + StrictMath.sin(a) * d;
            double fromCentre = Math.sqrt((lx - cx) * (lx - cx) + (lz - cz) * (lz - cz));
            r = Math.min(r, limit - fromCentre);
            if (r > 0.02 * m) addLobe(lx, lz, r);
        }
        for (int k = 0; k < rangeCount && ranges < rangeX.length; k++) {
            double a = rnd(0, 2 * Math.PI), d = rnd(0.1, 0.6) * r0;
            double sx = x + StrictMath.cos(a) * d, sz = z + StrictMath.sin(a) * d;
            double dir = rnd(0, 2 * Math.PI), len = rnd(0.9, 1.7) * r0;
            double ux = StrictMath.cos(dir), uz = StrictMath.sin(dir);
            int pts = 6;
            double[] px = new double[pts], pz = new double[pts];
            for (int q = 0; q < pts; q++) {
                double along = (q / (double) (pts - 1) - 0.5) * len, side = rnd(-0.12, 0.12) * len;
                px[q] = sx + ux * along - uz * side;
                pz[q] = sz + uz * along + ux * side;
            }
            rangeX[ranges] = px;
            rangeZ[ranges] = pz;
            rangeWidth[ranges] = rnd(0.022, 0.040) * m / isl;
            rangeAmp[ranges++] = rnd(0.9, 1.35);
        }
    }

    /**
     * A peninsula: from the edge of the land round (x, z) (radius r0) out at a
     * random angle, a chain of `links` lobes, each a little smaller and turned
     * a little, starting at radius rStart (at most `limit` from the centre).
     */
    private void arm(double x, double z, double r0, double reach, double rStart, int links) {
        double cx = 0.5 * n, cz = 0.5 * n;
        double a = rnd(0, 2 * Math.PI), r = rStart * rnd(0.8, 1.3);
        double px = x + StrictMath.cos(a) * reach, pz = z + StrictMath.sin(a) * reach;
        for (int q = 0; q < links; q++) {
            double fromCentre = Math.hypot(px - cx, pz - cz), rr = Math.min(r, limit - fromCentre);
            if (rr < 0.012 * m) break;
            addLobe(px, pz, rr);
            a += rnd(-0.6, 0.6);
            double step = rr * rnd(1.0, 1.6);
            px += StrictMath.cos(a) * step;
            pz += StrictMath.sin(a) * step;
            r *= rnd(0.65, 0.9);
        }
    }

    /** A gulf: a disc cut out of the land near the coast of the land round (x, z) (radius r0). */
    private void gulf(double x, double z, double r0) {
        if (gulfs >= gulfX.length) return;
        double a = rnd(0, 2 * Math.PI), d = rnd(0.75, 1.05) * r0;
        gulfX[gulfs] = x + StrictMath.cos(a) * d;
        gulfZ[gulfs] = z + StrictMath.sin(a) * d;
        gulfR[gulfs] = rnd(0.18, 0.4) * r0;
        gulfS[gulfs++] = rnd(0.7, 1.4);
    }

    /** An island chain: 3-8 islands along a curved line off the land round (x, z) (radius r0), smaller towards its end. */
    private void chain(double x, double z, double r0) {
        double cx = 0.5 * n, cz = 0.5 * n;
        double a = rnd(0, 2 * Math.PI), d = r0 * rnd(1.05, 1.4);
        double px = x + StrictMath.cos(a) * d, pz = z + StrictMath.sin(a) * d;
        double dir = a + (rnd(0, 1) < 0.5 ? 1 : -1) * Math.PI / 2 + rnd(-0.5, 0.5), bend = rnd(-0.25, 0.25);
        double r = rnd(0.015, 0.045) * m / isl;
        int count = 3 + (int) rnd(0, 6);
        for (int q = 0; q < count; q++) {
            double fromCentre = Math.hypot(px - cx, pz - cz), rr = Math.min(r * rnd(0.6, 1.3), limit - fromCentre);
            if (rr > 0.006 * m) addLobe(px, pz, rr);
            dir += bend;
            double step = r * rnd(2.0, 3.5);
            px += StrictMath.cos(dir) * step;
            pz += StrictMath.sin(dir) * step;
            r *= rnd(0.8, 1.0);
        }
    }

    /** Islands anywhere within the border rule, radius minR .. maxR (shares of m), small ones more likely. */
    private void scattered(int count, double minR, double maxR) {
        double cx = 0.5 * n, cz = 0.5 * n;
        for (int k = 0; k < count; k++) {
            double a = rnd(0, 2 * Math.PI), d = rnd(0.1, 0.4) * m;
            double x = cx + StrictMath.cos(a) * d, z = cz + StrictMath.sin(a) * d;
            double u = rnd(0, 1), r = Math.min((minR + (maxR - minR) * u * u) * m, limit - d);
            if (r > 0.006 * m) addLobe(x, z, r);
        }
    }

    private void islands(int count, double minDist, double maxDist, double minR, double maxR) {
        for (int k = 0; k < count; k++) {
            double a = rnd(0, 2 * Math.PI), d = rnd(minDist, maxDist) * m;
            addLobe(0.5 * n + StrictMath.cos(a) * d, 0.5 * n + StrictMath.sin(a) * d, rnd(minR, maxR) * m);
        }
    }

    /**
     * Fewer, smaller plateaus (WorldSettings.smallPlateaus; the user,
     * 2026-11-26: "10% less common ... 70% of their current size"): each
     * plateau is dropped with chance PLATEAU_DROP and the others get
     * PLATEAU_SCALE of the radius. Large and many plateaus still happen, just
     * less often. The drop is decided by its own hash, and a dropped plateau
     * still takes its random draws, so the rest of the plan (lobes, ranges,
     * islands) comes out exactly as before.
     */
    // Drop 0.10 at first; the user, 2026-11-26: "it wasnt enough ... 90% -> 50% as common".
    static final double PLATEAU_DROP = 0.50, PLATEAU_SCALE = Math.sqrt(0.7);   // 70 % of the AREA (the user), so about 0.84 of the radius
    private boolean smallPlateaus;
    private int plateauCalls;

    private void plateau(double x, double z, double r0) {
        if (plateaus >= platX.length) return;
        double a = rnd(0, 2 * Math.PI), d = rnd(0.2, 0.8) * r0;
        double r = rnd(0.035, 0.07) * m, level = rnd(65, 105);
        if (smallPlateaus) {
            if (Hash.unit(Hash.of(rseed, plateauCalls++, 0x9A7EL)) < PLATEAU_DROP) return;
            r *= PLATEAU_SCALE;
        }
        platX[plateaus] = x + StrictMath.cos(a) * d;
        platZ[plateaus] = z + StrictMath.sin(a) * d;
        platR[plateaus] = r;
        platLevel[plateaus++] = level;
    }

    // ------------------------------------------------------------------------
    // Fields
    // ------------------------------------------------------------------------

    /**
     * Continentalness at local node position (i, j): > 0 land, 0 coast, more
     * negative further out to sea; about 1 at the centre of a lobe. Exactly
     * -1.5 inside the border sea band.
     */
    double continentalness(double i, double j) {
        if (pw != null) {
            double gx = (double) rx * n + i, gz = (double) rz * n + j;
            double c = pw.pocketCont(pw.plates.sample(gx, gz, null).cont, (long) Math.floor(gx), (long) Math.floor(gz));   // enclosed seas are land
            if (mushrooms > 0) c = Math.max(c, mushroomCont(i, j));
            return c;
        }
        double edge = Math.min(Math.min(i, j), Math.min(n - i, n - j)) / n;
        double fade = smoothstep(BORDER_SEA, BORDER_FADE_END, edge);
        if (fade <= 0) return -1.5;
        double gx = (double) rx * n + i, gz = (double) rz * n + j;   // global node coordinates for noise
        double f = 2.2 / m, fb = 1.0 / m;
        // The large warp fades out towards the border (border rule).
        double big = bigWarp * (1.0 - smoothstep(0.30 * n, 0.41 * n, Math.hypot(i - 0.5 * n, j - 0.5 * n)));
        double wi = i + 0.085 * m * Noise.fbm(seed + 11, gx * f, gz * f, 3) + big * Noise.fbm(seed + 17, gx * fb, gz * fb, 2);
        double wj = j + 0.085 * m * Noise.fbm(seed + 12, gx * f, gz * f, 3) + big * Noise.fbm(seed + 18, gx * fb, gz * fb, 2);
        double c = -1.5;
        for (int k = 0; k < lobes; k++) {
            double dx = wi - lobeX[k], dz = wj - lobeZ[k];
            double v = 1.0 - Math.sqrt(dx * dx + dz * dz) / lobeR[k];
            if (v > c) c = v;
        }
        for (int k = 0; k < gulfs; k++) {
            double v = 1.0 - Math.hypot(wi - gulfX[k], wj - gulfZ[k]) / gulfR[k];
            if (v > 0) c -= gulfS[k] * v;
        }
        // Coastline: broad bays and headlands plus fine indentation. Where the
        // noise lifts a patch of sea above 0 near a coast, an islet appears.
        c += rough * coastNoise(i, j);
        // Mushroom islands, unwarped (their shape and mask use the same disc), a
        // gently ragged shore.
        if (mushrooms > 0) c = Math.max(c, mushroomCont(i, j));
        return c * fade - (1.0 - fade) * 1.5;
    }

    /**
     * Plate worlds: continentalness at (i, j) as continentalness(i, j), filling smp
     * with the plates' sample there, so uplift and the sea floor can use it
     * without sampling the plates again (RegionGenerator.erodeExtended).
     */
    double continentalness(double i, double j, Plates.Sample smp) {
        double gx = (double) rx * n + i, gz = (double) rz * n + j;
        pw.plates.sample(gx, gz, smp);
        double c = pw.pocketCont(smp.cont, (long) Math.floor(gx), (long) Math.floor(gz));
        if (mushrooms > 0) c = Math.max(c, mushroomCont(i, j));
        return c;
    }

    /** Plate worlds: uplift(i, j, cont) from the plates' sample there (continentalness(i, j, smp)). */
    double uplift(double i, double j, double cont, Plates.Sample smp) {
        return plateUplift(seed, pw.plates, smp, cont, (double) rx * n + i, (double) rz * n + j);
    }

    /** Plate worlds' uplift at global node point (gx, gz), from the plates' sample s there. */
    static double plateUplift(long seed, Plates p, Plates.Sample s, double cont, double gx, double gz) {
        return Continent.macroUplift(seed, p, s, cont, gx, gz) * (0.8 + 0.4 * Noise.fbm(seed + 23, gx / 7.0, gz / 7.0, 2));
    }
    /** The mushroom islands' part of continentalness at (i, j) (-inf off them). */
    private double mushroomCont(double i, double j) {
        double gx = (double) rx * n + i, gz = (double) rz * n + j, c = Double.NEGATIVE_INFINITY;
        for (int k = 0; k < mushrooms; k++) {
            double v = 1.0 - Math.hypot(i - mushX[k], j - mushZ[k]) / mushR[k] + 0.12 * Noise.fbm(seed + 19, gx / 4.0, gz / 4.0, 2);
            if (v > c) c = v;
        }
        return c;
    }

    /**
     * The coastline part of continentalness at local node position (i, j):
     * above 0 it pushes the coast out (headlands, islets), below 0 it cuts it
     * in (bays); about -0.25 .. 0.25. Coast uses it: headlands tend to cliffs,
     * bays to beaches.
     */
    double coastNoise(double i, double j) {
        double gx = (double) rx * n + i, gz = (double) rz * n + j;
        if (pw != null) return pw.plates.coastNoise(gx, gz);
        return 0.24 * Noise.fbm(seed + 13, gx * 5.0 / m, gz * 5.0 / m, 3)
             + 0.10 * Noise.fbm(seed + 15, gx * 22.0 / m, gz * 22.0 / m, 4);
    }

    /**
     * Tectonic uplift, about 0.05 in lowlands to 1+ on range crests. The
     * erosion solver turns this into elevation: high uplift = mountains.
     */
    double uplift(double i, double j, double cont) {
        double gx = (double) rx * n + i, gz = (double) rz * n + j;
        if (pw != null) {
            return plateUplift(seed, pw.plates, pw.plates.sample(gx, gz, null), cont, gx, gz);
        }
        double inland = smoothstep(0.0, 0.5, cont);
        double u = 0.06 + 0.09 * inland + 0.12 * Math.max(0, Noise.fbm(seed + 21, gx * 9.0 / n, gz * 9.0 / n, 4));
        double mod = 0.6 + 0.4 * Noise.fbm(seed + 22, gx * 14.0 / n, gz * 14.0 / n, 2);
        for (int k = 0; k < ranges; k++) {
            double d = distToPolyline(i, j, rangeX[k], rangeZ[k]) / rangeWidth[k];
            if (d < 3) u += rangeAmp[k] * StrictMath.exp(-d * d) * mod;   // StrictMath: bit-identical on every JVM
        }
        u += 0.35 * plateauMask(i, j);        // Rock hardness varies from place to place; breaks up the regular
        // "combed" look that uniform erosion gives to hillsides.
        u *= 0.8 + 0.4 * Noise.fbm(seed + 23, gx / 7.0, gz / 7.0, 2);
        // Coasts are lower, but not flat: 0.55 keeps sea cliffs where a range meets the sea.
        return u * (0.55 + 0.45 * smoothstep(-0.02, 0.14, cont));
    }

    /**
     * Distance from plateau k's centre in units of its radius at (i, j), its
     * outline not a circle (the user: plateaus and their map layer were
     * "still circular"): the point is warped by noise a third of the radius
     * across, and the radius varies round the centre by two waves of the
     * plateau's own.
     */
    private double plateauDist(int k, double i, double j) {
        double gx = (double) rx * n + i, gz = (double) rz * n + j, r = platR[k], f = 1.2 / r;
        double wi = i + 0.55 * r * Noise.fbm(seed + 31 + k, gx * f, gz * f, 2);
        double wj = j + 0.55 * r * Noise.fbm(seed + 41 + k, gx * f, gz * f, 2);
        double dx = wi - platX[k], dz = wj - platZ[k], th = Math.atan2(dz, dx);
        long h = Hash.of(rseed, 0x504C4154L, k);
        double lobes = 1.0 + (0.2 + 0.25 * Hash.unit(h)) * Math.cos(2 * th + 6.28 * Hash.unit(Hash.mix(h)))
                           + (0.1 + 0.2 * Hash.unit(Hash.mix(h + 1))) * Math.cos(3 * th + 6.28 * Hash.unit(Hash.mix(h + 2)));
        lobes = Math.max(0.35, lobes);
        return Math.sqrt(dx * dx + dz * dz) / (r * lobes);
    }

    /** 0..1 membership of the strongest plateau at (i, j). */
    double plateauMask(double i, double j) {
        double m = 0;
        for (int k = 0; k < plateaus; k++) {
            double v = 1.0 - smoothstep(0.6, 1.0, plateauDist(k, i, j));
            if (v > m) m = v;
        }
        return m;
    }

    /**
     * Terrace level (base blocks) of the plateau that dominates at (i, j): its
     * own level, varied by +-PLAT_VARY by a noise about 12 nodes across, plus
     * up to PLAT_LIFT more where a broader noise is high (the user: "too flat
     * ... make their height a bit more random and potentially raise them 0-20
     * blocks higher at places"); a flat top made every lake on it a disc.
     */
    double plateauLevel(double i, double j) {
        double best = 0, level = 80;
        for (int k = 0; k < plateaus; k++) {
            double v = 1.0 - plateauDist(k, i, j);
            if (v > best) { best = v; level = platLevel[k]; }
        }
        double gx = (double) rx * n + i, gz = (double) rz * n + j;
        // Twice the variation in new worlds (smallPlateaus: "2x less smooth").
        level += (smallPlateaus ? 2 * PLAT_VARY : PLAT_VARY) * Noise.fbm(seed + 51, gx / 12.0, gz / 12.0, 3);
        level += PLAT_LIFT * smoothstep(0.0, 0.5, Noise.fbm(seed + 52, gx / 35.0, gz / 35.0, 2));
        return level;
    }

    static final double PLAT_VARY = 6.0, PLAT_LIFT = 20.0;


    /** Distance from (i, j) to the nearest range's crest line, in that range's widths (a large number: no range). For diagnostics. */
    double rangeDistance(double i, double j) {
        double best = 1e9;
        for (int k = 0; k < ranges; k++) best = Math.min(best, distToPolyline(i, j, rangeX[k], rangeZ[k]) / rangeWidth[k]);
        return best;
    }

    private static double distToPolyline(double x, double z, double[] px, double[] pz) {
        double best = Double.MAX_VALUE;
        for (int k = 0; k + 1 < px.length; k++) {
            double ex = px[k + 1] - px[k], ez = pz[k + 1] - pz[k];
            double t = ((x - px[k]) * ex + (z - pz[k]) * ez) / (ex * ex + ez * ez);
            t = t < 0 ? 0 : (t > 1 ? 1 : t);
            double dx = x - (px[k] + ex * t), dz = z - (pz[k] + ez * t);
            double d = dx * dx + dz * dz;
            if (d < best) best = d;
        }
        return Math.sqrt(best);
    }

    /**
     * Deep sea floor in BASE blocks (negative), as a function of GLOBAL node
     * indices only. Region border nodes and "virtual" nodes beyond a region's
     * grid both come from here, which is why neighbouring regions agree.
     */
    static double oceanFloorBase(long seed, long gi, long gj, boolean deep) {
        double f = Noise.fbm(seed + 31, gi / 70.0, gj / 70.0, 3);
        if (!deep) return -(38.0 + 13.0 * f);
        // Deep oceans (WorldSettings.deepOceans; the user, 2026-11-26: "allow
        // oceans to reach deepslate level (but not more), so they are quite
        // deep"): 12 blocks deeper on average, and the deepest parts eased
        // into DEEP_FLOOR_MAX (y 1 at y scale 1: the floor's stone becomes
        // deepslate from y 8 down to 0) instead of cut flat at it.
        double d = 50.0 + 13.0 * f, knee = DEEP_FLOOR_MAX - 10.0;
        if (d > knee) d = knee + 10.0 * (1.0 - Math.exp(-(d - knee) / 10.0));
        return -d;
    }

    /** Deepest deep-ocean floor, base blocks below the top sea water block (62 - 61 = y 1 at y scale 1). */
    static final double DEEP_FLOOR_MAX = 61.0;
}
