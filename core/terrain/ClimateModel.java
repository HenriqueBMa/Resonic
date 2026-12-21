package core.terrain;

import core.util.Hash;
import core.util.Noise;

/**
 * Large-scale climate on the node grid.
 *
 * TEMPERATURE at sea level is a GLOBAL function (same formula in every
 * region): one temperature theme per region (latitude and chance), blended
 * across the sea between regions. Range about [-1, 1]: -1 polar, 0
 * temperate, +1 tropical. Altitude cooling is applied later, per query, from
 * the actual height.
 *
 * HUMIDITY is computed per region from geography: moist air comes off the sea
 * with the prevailing wind, dries out with distance over land, rains out on
 * the windward side of mountains and leaves a rain shadow behind them. That
 * gives deserts in continental interiors and behind ranges, and wet coasts,
 * without hand-placing anything. Range [0, 1].
 */
final class ClimateModel {
    private ClimateModel() {}

    /** Only ground higher than this (base blocks) casts a rain shadow (humidity). */
    static final double SHADOW_MIN = 100.0;

    /**
     * Sea-level temperature at a global node position (gx, gz count nodes from
     * the low corner of region 0, which lies half a region before the world
     * origin; see Region.originOf).
     *
     * Each region, i.e. each continent, island or group of islands, has one
     * temperature THEME (regionTheme). Between region centres the themes blend
     * with a cosine weight, so a landmass keeps its own theme and only drifts
     * a little towards its neighbours' near its coasts (about a quarter of the
     * way at a continent's edge); the real change happens over the deep sea
     * between regions. Plus a small wobble, so zone borders are never smooth
     * curves. Altitude cooling comes on top, per query.
     *
     * Measured with ClimateDiag (8 seeds, 3 x 3 regions each): 1-2 temperature
     * bins per region instead of 2-3 with the old global formula (north-south
     * bands plus broad noise ~5000 blocks across: bands 24000 blocks apart
     * cross a whole continent). Rejected: stretching bands and noise, because
     * latitude_period_blocks is a setting every existing config file states.
     * Rejected too: regional patches ~500 blocks across (tried 2026-11-17),
     * which put snow on every island.
     */
    static double seaLevelTemperature(long seed, WorldSettings s, double gx, double gz) {
        int n = s.regionCells;
        double ux = gx / n - 0.5, uz = gz / n - 0.5;     // region coordinates: region r's centre at r
        int rx = (int) Math.floor(ux), rz = (int) Math.floor(uz);
        double fx = blend(ux - rx), fz = blend(uz - rz);
        double t0 = regionTheme(seed, s, rx, rz) * (1 - fx) + regionTheme(seed, s, rx + 1, rz) * fx;
        double t1 = regionTheme(seed, s, rx, rz + 1) * (1 - fx) + regionTheme(seed, s, rx + 1, rz + 1) * fx;
        double wobble = 0.14 * Noise.fbm(seed + 44, gx / 70.0, gz / 70.0, 3);
        // Rejected (2026-11-26): a slower wobble in hot themes for bigger
        // deserts. The temperature also sets evaporation, so hot islands lost
        // their rivers ("islands have no rivers at all"); deserts now grow
        // into the savanna band instead (WorldModel.TEMP_KNOTS_V2), which
        // only changes the biome, not the climate the rivers see.
        return t0 * (1 - fz) + t1 * fz + wobble + s.temperatureOffset;
    }

    /**
     * seaLevelTemperature with only share of its wobble: the landmass's own
     * climate, for what spans a whole landmass (Glaciers' ice sheets: with
     * the full wobble their edge frayed into patches and holes).
     */
    static double steadyTemperature(long seed, WorldSettings s, double gx, double gz, double share) {
        return seaLevelTemperature(seed, s, gx, gz) - (1 - share) * 0.14 * Noise.fbm(seed + 44, gx / 70.0, gz / 70.0, 3);
    }

    /** Cosine blend weight from a region's centre (0) to the next one's (1). */
    private static double blend(double t) {
        return 0.5 - 0.5 * StrictMath.cos(Math.PI * t);
    }

    /**
     * Temperature theme of region (rx, rz), about -1..1: its latitude (the
     * north-south band at its centre, latitude_period_blocks from one warm
     * band to the next) blended by latitude_strength with a random draw. The
     * bands start at a seed-chosen phase, so the climate around the origin
     * (all of a small map) differs from seed to seed. (They used to be phased
     * from region 0's corner, which put the origin near the warm peak in
     * every seed: snowy lowland never appeared near spawn.)
     */
    static double regionTheme(long seed, WorldSettings s, long rx, long rz) {
        double t = rawTheme(seed, s, rx, rz);
        return s.climateZones ? zonePush(seed, s, rx, rz, t) : t;
    }

    /** regionTheme without the climate zones. */
    static double rawTheme(long seed, WorldSettings s, long rx, long rz) {
        double periodNodes = s.latitudePeriodBlocks / 16.0;
        double phase = 2.0 * Math.PI * Hash.unit(Hash.of(seed, 0x4C4154L));
        double band = StrictMath.sin(2.0 * Math.PI * rz * s.regionCells / periodNodes + phase);
        double draw = Hash.signed(Hash.of(seed ^ 0x54484D45L, rx, rz));
        return s.latitudeStrength * band + (1.0 - s.latitudeStrength) * draw;
    }

    /**
     * Climate zones (the user, 2026-12-12: "it would be cool if sometimes an
     * extreme temperature could expand over a bigger area"; before them half
     * the hot areas were one region, and the pockets all looked alike). The
     * regions are grouped into cells ZONE_CELL x ZONE_CELL regions; a cell
     * holds a zone with chance ZONE_CHANCE, hot or cold by chance, centred
     * somewhere in it, ZONE_R_MIN .. ZONE_R_MAX regions in radius. Each
     * region's theme moves towards the zone's (ZONE_HOT, ZONE_COLD) by up to
     * ZONE_PUSH: fully within ZONE_CORE of the radius, fading out to its edge,
     * and only ever towards it (a colder region in a cold zone stays as cold).
     * The themes still blend from region to region as before. Cold zones stop
     * short of the ice sheets' cold (Glaciers.SHEET_LINE): those stay the
     * coldest landmasses' own.
     * A zone only grows out of a region already hot or cold (its centre's own theme
     * ZONE_SEED or more either way), and of that kind (the user, 2026-12-13: "I only
     * wanted it to occasionally allow for bigger concentrations of extreme temperatures
     * for bigger rare deserts, not for there to be a change in temperature distribution";
     * zones of either kind anywhere had pushed about a fifth of the regions, and a
     * 2600-block border stats run showed snowy plains and taiga each at 5 to 6 %).
     */
    static final double ZONE_SEED = 0.5;
    static final int ZONE_CELL = 5;
    static final double ZONE_CHANCE = 0.3, ZONE_R_MIN = 1.6, ZONE_R_MAX = 2.8, ZONE_PUSH = 0.85, ZONE_CORE = 0.4;
    static final double ZONE_HOT = 0.8, ZONE_COLD = -0.8;

    static double zonePush(long seed, WorldSettings s, long rx, long rz, double t) {
        long cx = Math.floorDiv(rx, ZONE_CELL), cz = Math.floorDiv(rz, ZONE_CELL);
        double hot = 0, cold = 0;
        for (int dz = -1; dz <= 1; dz++)
            for (int dx = -1; dx <= 1; dx++) {
                long h = Hash.of(seed ^ 0x5A4F4E45L, cx + dx, cz + dz);
                if (Hash.unit(h) >= ZONE_CHANCE) continue;
                long h1 = Hash.mix(h), h2 = Hash.mix(h1), h3 = Hash.mix(h2), h4 = Hash.mix(h3);
                double zx = (cx + dx + Hash.unit(h1)) * ZONE_CELL, zz = (cz + dz + Hash.unit(h2)) * ZONE_CELL;
                double ct = rawTheme(seed, s, (long) Math.floor(zx), (long) Math.floor(zz));
                if (Math.abs(ct) < ZONE_SEED) continue;                     // no extreme to grow from
                double rad = ZONE_R_MIN + (ZONE_R_MAX - ZONE_R_MIN) * Hash.unit(h3);
                double d = Math.hypot(rx + 0.5 - zx, rz + 0.5 - zz) / rad;
                if (d >= 1) continue;
                double u = Math.max(0, (d - ZONE_CORE) / (1 - ZONE_CORE));
                double w = ZONE_PUSH * (1 - u * u * (3 - 2 * u));
                if (ct > 0) hot = Math.max(hot, w); else cold = Math.max(cold, w);
            }
        if (hot > 0) t = Math.max(t, t + hot * (ZONE_HOT - t));
        if (cold > 0) t = Math.min(t, t + cold * (ZONE_COLD - t));
        return t;
    }

    /**
     * @param cont    continentalness per node (land where > 0)
     * @param relief0 expected elevation per node before erosion (base blocks); only its large shape matters
     * @return humidity per node, 0..1
     */
    /** Plate worlds: spacing of the global plan grid the humidity walk reads beyond the region (nodes). */
    static final int PAD_STEP = 3;
    /** Humidity fan (plate worlds): rays, and half its angle in degrees. */
    static final int FAN = 5;
    static final double FAN_DEG = 10;

    static float[] humidity(long seed, WorldSettings s, RegionLayout layout, float[] cont, float[] relief0) {
        return humidity(seed, s, layout, cont, relief0, layout.n, 0);
    }

    /**
     * On a grid of n x n nodes whose node (off, off) is the layout's node (0, 0)
     * (plate worlds: a region's grid extended by a margin, RegionGenerator.erodeExtended).
     */
    /**
     * Nodes of water over which the air regains 1/e of what it lacks (40, then
     * 160 for the user's "4x slower"; 70 once the open-sea run grew to 96:
     * 0.35 behind the seed 0 gulf at 943 2795, the user asked about 0.4). 140
     * since 2026-12-04, with the lakes' moisture (the user: "make moisture gain
     * over bodies of water be 2 times slower").
     */
    static final double RECHARGE = 140.0;
    /** Lakes' moisture (withLakes): followed this many nodes downwind, falling to 1/e over LAKE_DECAY nodes of land. */
    static final int LAKE_REACH = 56, LAKE_BLUR = 2;
    static final double LAKE_DECAY = 20.0;

    /**
     * The humidity with the lakes' moisture added (the user, 2026-12-04:
     * "shouldnt bodies of water also create humidity?"; plate worlds). The
     * humidity is worked out before there are lakes (it makes the rain that
     * fills them), so the lakes add theirs afterwards, for the biomes only:
     * the rain, rivers and lakes stay as they are. Air crossing a lake regains
     * part of what it lacks, as over the sea (RECHARGE), and loses it again over
     * land within about LAKE_DECAY nodes (the lake's moisture rains out near
     * it: lake-effect rain), looked for up to LAKE_REACH nodes upwind in the
     * same fan of directions as the sea's. A lake 20 nodes across adds about
     * 13 % of what the air lacks.
     *
     * @param hum    the region's humidity (n x n)
     * @param lakeId the river network's lakes, a grid of w x w nodes whose node
     *               (ap, ap) is the region's (0, 0); ap must be at least
     *               LAKE_REACH + 2 x LAKE_BLUR, so both regions at a border see
     *               the same lakes
     */
    static float[] withLakes(WorldSettings s, RegionLayout layout, float[] hum, float[] cont, int n, int[] lakeId, int w, int ap) {
        boolean any = false;
        for (int id : lakeId) if (id >= 0) { any = true; break; }
        if (!any) return hum;
        int rays = s.plateContinents ? FAN : 1;
        double[] rwx = new double[rays], rwz = new double[rays];
        for (int r = 0; r < rays; r++) {
            double ang = rays == 1 ? 0 : Math.toRadians(-FAN_DEG + 2.0 * FAN_DEG * r / (rays - 1));
            rwx[r] = layout.windX * Math.cos(ang) - layout.windZ * Math.sin(ang);
            rwz[r] = layout.windX * Math.sin(ang) + layout.windZ * Math.cos(ang);
        }
        double gain = 1 - Math.exp(-1 / RECHARGE), loss = Math.exp(-1 / LAKE_DECAY);
        // The moisture gained (as a share of what the air lacks), on the region
        // and a ring of 2 x LAKE_BLUR nodes round it, so the blur below is the
        // same on both sides of a border.
        int m = 2 * LAKE_BLUR, e = n + 2 * m;
        float[] got = new float[e * e];
        for (int j = 0; j < e; j++) {
            for (int i = 0; i < e; i++) {
                double sum = 0;
                for (int r = 0; r < rays; r++) {
                    double g = 0;
                    for (int k = LAKE_REACH; k >= 0; k--) {
                        int qi = (int) Math.floor(i - m + ap - rwx[r] * k + 0.5), qj = (int) Math.floor(j - m + ap - rwz[r] * k + 0.5);
                        boolean lake = qi >= 0 && qj >= 0 && qi < w && qj < w && lakeId[qj * w + qi] >= 0;
                        g = lake ? g + (1 - g) * gain : g * loss;
                    }
                    sum += g;
                }
                got[j * e + i] = (float) (sum / rays);
            }
        }
        // Box blurs (radius LAKE_BLUR), each over a ring less: the lake's edge
        // is a step on the node grid.
        for (int pass = 0; pass < 2; pass++) {
            float[] t = new float[e * e];
            for (int j = LAKE_BLUR; j < e - LAKE_BLUR; j++) {
                for (int i = LAKE_BLUR; i < e - LAKE_BLUR; i++) {
                    float sum = 0;
                    for (int dj = -LAKE_BLUR; dj <= LAKE_BLUR; dj++) for (int di = -LAKE_BLUR; di <= LAKE_BLUR; di++) sum += got[(j + dj) * e + i + di];
                    t[j * e + i] = sum / ((2 * LAKE_BLUR + 1) * (2 * LAKE_BLUR + 1));
                }
            }
            got = t;
        }
        float[] out = hum.clone();
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int c = j * n + i;
                if (cont[c] <= 0) continue;                              // the sea keeps its 0.7
                double g = got[(j + m) * e + i + m];
                out[c] = (float) Noise.clamp(hum[c] + (1 - hum[c]) * g, 0, 1);
            }
        }
        return out;
    }

    static float[] humidity(long seed, WorldSettings s, RegionLayout layout, float[] cont, float[] relief0, int n, int off) {
        float[] hum = new float[n * n];
        // Wind 40 % stronger since 2026-11-19 (the user: carry water further
        // inland; first 50 %, then 40 % to keep deserts common): moisture falls
        // to 1/e over 154 nodes of land (was 110), and the walk looks 1.4 times
        // as far upwind (was 60 steps, 180 nodes).
        // Plate worlds carry it twice as far again (the user, 2026-12-03: "let humidity
        // be carried about twice as deep inland"): 1/e over 308 nodes, looking 504 upwind
        // (in steps of 4 nodes, so the walk costs 1.5 times as much, not twice).
        // And twice again (the user, 2026-12-04: "double again how deep wind carries
        // rain"): 1/e over 616 nodes, looking 1008 upwind in steps of 6.
        final int STEP = s.plateContinents ? 6 : 3, STEPS = s.plateContinents ? 168 : 84;   // look up to 252 (1008) nodes upwind
        final double DECAY = s.plateContinents ? 616.0 : 154.0;   // nodes of land over which sea moisture falls to 1/e
        // This many nodes of water in a row count as the open sea (24 until
        // 2026-11-20: a gulf 22 nodes across reset the air to the ocean's; seed 0,
        // 0.19 before it at 450 2235, 0.82 after it at 943 2795; the user: about 0.4).
        final double OPEN_SEA = 96.0;
        int[] path = new int[STEPS + 1];
        // Plate worlds: land crosses the region border, so the walk goes on past
        // it, reading the global plan on a grid PAD_STEP nodes apart (outside
        // nodes get index -1 - their place in that grid). The grid is global
        // (global nodes a x PAD_STEP), the same for every region and erosion grid,
        // and PlateWorld.pad caches it (the user, 2026-12-04: "speed up /resonic
        // map again": it was sampled afresh for every grid, offset by the grid's
        // own origin, about 40 % of making a region). Mushroom islands past the
        // grid are no longer in it (they were only the region's own).
        final int reach = STEP * STEPS + PAD_STEP, ps = (n + 2 * reach) / PAD_STEP + 2;
        final long gx0 = (long) layout.rx * layout.n - off, gz0 = (long) layout.rz * layout.n - off;   // global node of grid index 0
        final long a0 = Math.floorDiv(gx0 - reach, PAD_STEP), b0 = Math.floorDiv(gz0 - reach, PAD_STEP);
        float[] padC = null, padR = null;
        if (layout.pw != null) {
            padC = new float[ps * ps];
            padR = new float[ps * ps];
            layout.pw.pad(a0, b0, ps, padC, padR);
        }
        // The air comes from a fan of directions round the wind (plate worlds: the user,
        // 2026-12-03: "the humidity lines are far too straight ... let clouds spread to the
        // sides at a X +- 10 degree angle so a thin line of humidity gets correctly
        // dissipated, same as a thin line of un-humidity gets overtaken"): FAN rays from
        // -FAN_DEG to +FAN_DEG, each walked as below, their humidity averaged. A feature
        // upwind is spread over a width growing with its distance.
        int rays = s.plateContinents ? FAN : 1;
        double[] rwx = new double[rays], rwz = new double[rays];
        for (int r = 0; r < rays; r++) {
            double ang = rays == 1 ? 0 : Math.toRadians(-FAN_DEG + 2.0 * FAN_DEG * r / (rays - 1));
            rwx[r] = layout.windX * Math.cos(ang) - layout.windZ * Math.sin(ang);
            rwz[r] = layout.windX * Math.sin(ang) + layout.windZ * Math.cos(ang);
        }
        // With the fan the walks run on every third node only (5 walks a node made a
        // region 3 times slower) and are interpolated between; two blurs follow anyway.
        int sub = rays > 1 ? 3 : 1;
        float[] air = new float[n * n];
        for (int j = 0; j < n; j++) {
            if (j % sub != 0 && j != n - 1) continue;
            for (int i = 0; i < n; i++) {
                if (i % sub != 0 && i != n - 1) continue;
                int c = j * n + i;
                if (cont[c] <= 0 && sub == 1) continue;
                double fanSum = 0;
                for (int ray = 0; ray < rays; ray++) {
                // Upwind until open sea (OPEN_SEA nodes of water in a row), the
                // region's edge or STEPS; then the air is followed back downwind:
                // over land its moisture falls (1/e over DECAY nodes), over water
                // it recovers towards 1 (1/e of the gap over RECHARGE nodes).
                // Until 2026-11-20 the walk stopped at the first sea node, so a
                // small inlet or a pocket of sea gave the land behind it the
                // moisture of the open ocean (the user: humidity "resets
                // immediately after it reaches any pocket of ocean").
                double barrier = 0;
                int steps = 0, seaRun = 0;
                for (int k = 1; k <= STEPS; k++) {
                    int qi = (int) Math.floor(i - rwx[ray] * STEP * k + 0.5);
                    int qj = (int) Math.floor(j - rwz[ray] * STEP * k + 0.5);
                    int q;
                    float cq, rq;
                    if (qi >= 0 && qj >= 0 && qi < n && qj < n) {
                        q = qj * n + qi;
                        cq = cont[q];
                        rq = relief0[q];
                    } else if (padC != null) {
                        int a = (int) (Math.floorDiv(gx0 + qi, PAD_STEP) - a0), b = (int) (Math.floorDiv(gz0 + qj, PAD_STEP) - b0);
                        if (a < 0 || b < 0 || a >= ps || b >= ps) break;
                        q = -1 - (b * ps + a);
                        cq = padC[b * ps + a];
                        rq = padR[b * ps + a];
                    } else break;
                    path[k] = q;
                    steps = k;
                    if (cq <= 0) {
                        seaRun += STEP;
                        if (seaRun >= OPEN_SEA) break;                // open sea: the air starts saturated here
                    } else {
                        seaRun = 0;
                        if (rq > barrier) barrier = rq;
                    }
                }
                double moist = 1.0;
                for (int k = steps; k >= 1; k--) {
                    int pq = path[k];
                    if ((pq >= 0 ? cont[pq] : padC[-1 - pq]) <= 0) moist += (1.0 - moist) * (1.0 - StrictMath.exp(-STEP / RECHARGE));
                    else moist *= StrictMath.exp(-STEP / DECAY);
                }
                double fromSea = moist;
                // Rain shadow only behind ground over SHADOW_MIN (100 base blocks;
                // the user, 2026-11-20: moisture "should only be stopped by
                // terrain over 100 meters and ... going further inland"). Before,
                // any ground 25 blocks above the point upwind cast one, so a line
                // of hills or a coastal plateau dried the land behind it.
                double shadow = StrictMath.exp(-Math.max(0, barrier - Math.max(SHADOW_MIN, relief0[c] + 25)) / 45.0);
                fanSum += 0.12 + 0.88 * fromSea * shadow;
                }
                air[c] = (float) (fanSum / rays);
            }
        }
        if (sub > 1) {
            for (int j = 0; j < n; j++) {
                if (j % sub != 0 && j != n - 1) continue;
                for (int i = 0; i < n; i++) {
                    if (i % sub == 0 || i == n - 1) continue;
                    int i0 = i / sub * sub, i1 = Math.min(i0 + sub, n - 1);
                    float t = (float) (i - i0) / (i1 - i0);
                    air[j * n + i] = (1 - t) * air[j * n + i0] + t * air[j * n + i1];
                }
            }
            for (int j = 0; j < n; j++) {
                if (j % sub == 0 || j == n - 1) continue;
                int j0 = j / sub * sub, j1 = Math.min(j0 + sub, n - 1);
                float t = (float) (j - j0) / (j1 - j0);
                for (int i = 0; i < n; i++) air[j * n + i] = (1 - t) * air[j0 * n + i] + t * air[j1 * n + i];
            }
        }
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int c = j * n + i;
                if (cont[c] <= 0) { hum[c] = 0.7f; continue; }
                double v = air[c];
                // Windward slopes squeeze rain out of rising air.
                int ui = (int) Math.floor(i - layout.windX * 5 + 0.5), uj = (int) Math.floor(j - layout.windZ * 5 + 0.5);
                if (ui >= 0 && uj >= 0 && ui < n && uj < n) {
                    v += 0.25 * Noise.clamp((relief0[c] - relief0[uj * n + ui]) / 30.0, 0, 1);
                }
                double gx = (double) layout.rx * layout.n + i - off, gz = (double) layout.rz * layout.n + j - off;
                v = v * (0.85 + 0.35 * Noise.fbm(seed + 42, gx / 90.0, gz / 90.0, 3))
                  + 0.18 * Noise.fbm(seed + 43, gx / 200.0, gz / 200.0, 2) + s.humidityOffset;
                hum[c] = (float) Noise.clamp(v, 0, 1);
            }
        }
        // Two box blurs remove the streaks left by the discrete upwind march.
        float[] tmp = new float[n * n];
        for (int pass = 0; pass < 2; pass++) {
            for (int j = 0; j < n; j++) {
                for (int i = 0; i < n; i++) {
                    float sum = 0;
                    int cnt = 0;
                    for (int dj = -2; dj <= 2; dj++) {
                        for (int di = -2; di <= 2; di++) {
                            int qi = i + di, qj = j + dj;
                            if (qi < 0 || qj < 0 || qi >= n || qj >= n) continue;
                            sum += hum[qj * n + qi];
                            cnt++;
                        }
                    }
                    tmp[j * n + i] = sum / cnt;
                }
            }
            System.arraycopy(tmp, 0, hum, 0, n * n);
        }
        return hum;
    }
}
