package core.terrain;

import static core.util.Noise.smoothstep;

import core.rivers.FlowField;
import core.rivers.FlowRouter;
import core.rivers.RiverNetwork;
import core.util.Hash;
import core.util.Noise;

/**
 * Builds one {@link Region}. Pure function of (seed, settings, rx, rz):
 * single-threaded, no shared state, no randomness other than hashes.
 *
 * Pipeline (each step documented in TERRAIN.md):
 *   1. layout fields: continentalness, uplift, initial dome, sea floor
 *   2. climate: temperature (global), humidity (upwind march), rain for the erosion
 *   3. erosion: stream-power iterations
 *   4. shaping: plateau terraces, soft height cap, y scale
 *   5. wetness (water left after evaporation, see runoff) and lake basins in
 *      valleys (how many by the wetness, sized by the water flowing in)
 *   6. final flow routing and river network (lakes in natural hollows: RiverRasterizer)
 * Cliff coasts (Coast) run through it: their character is decided in step 1,
 * the raised land behind them and their deeper sea floor are added in step 4
 * (from the drainage the erosion left), and their faces are part of the
 * ground the network sees (6).
 */
public final class RegionGenerator {
    private RegionGenerator() {}

    static final int EROSION_ITERATIONS = 12;

    /** Told which step a region being made on this thread is at, or null (the map's progress page: ParamMap). */
    public static final ThreadLocal<java.util.function.Consumer<String>> STEP = new ThreadLocal<>();

    private static void step(String what, int rx, int rz) {
        java.util.function.Consumer<String> c = STEP.get();
        if (c != null) c.accept(what + " in region " + rx + ", " + rz);
    }

    public static Region generate(long seed, WorldSettings s, int rx, int rz) {
        // Plate worlds (TECTONICS-PLAN.md): the plan comes from the global plate
        // field, the outer ring of nodes is pinned to the continent's macro
        // terrain (Halo), rivers of the continent enter over the border (inlets).
        PlateWorld pw = s.plateContinents ? PlateWorld.of(seed, s) : null;
        // Plate worlds: the river network reaches APRON nodes into the
        // neighbours, over their own ground (PlateWorld.groundAround).
        Ground[][] around = pw != null ? pw.groundAround(rx, rz) : null;
        return network(seed, s, pw, around != null ? around[1][1] : ground(seed, s, null, rx, rz), around);
    }

    /**
     * A region before its river network (steps 1 to 5, the final routing on its
     * own grid and its coast): all that its neighbours' networks read where they
     * reach over the border. Never changed once made (neighbours share it).
     */
    record Ground(int rx, int rz, RegionLayout layout, Halo halo, boolean[] fixed, float[] cont, float[] h, float[] temp, float[] humid,
                  float[] riverRunoff, float[] wetness, float[] evaporation, FlowField flow, float[] inflow, Coast coast, Volcanoes.Field volc,
                  java.util.List<double[]> fingers, java.util.List<Deltas.Built> deltas, byte[] deltaKind, byte[] deltaZone, long salt,
                  float[] iceFlow, float[] iceCut, Glaciers.Today iceEx, float[] iceBase, float[] iceExPad, float[] iceShaped) {}

    /** Steps 1 to 5 of region (rx, rz) (pw: the plate world, null in other worlds). */
    static Ground ground(long seed, WorldSettings s, PlateWorld pw, int rx, int rz) {
        int n = s.regionCells, nn = n * n;
        // The region and its 8 neighbours are eroded first, all at the same time:
        // their borders are cross-faded (PlateWorld.blendedBase), and one after
        // another the 9 erosions were most of a region's time (about 15 of 20 s).
        step(pw != null ? "eroding the ground of the region and its 8 neighbours" : "laying out the land", rx, rz);
        if (pw != null) pw.erodeAround(rx, rz);
        step("laying out the land", rx, rz);
        RegionLayout layout = pw != null ? new RegionLayout(seed, rx, rz, n, pw)
            : new RegionLayout(seed, rx, rz, n, s.landType, s.landSizeBlocks / s.cellSize(), s.smallPlateaus);
        Halo halo = pw != null ? new Halo(pw, rx, rz, n) : null;
        boolean[] fixed = null;
        float[] cont = new float[nn], h = new float[nn], uplift = new float[nn], temp = new float[nn];
        float[] relief0 = new float[nn];

        // ---- 1. layout ---------------------------------------------------------
        for (int j = 0; j < n; j++)
            for (int i = 0; i < n; i++) cont[j * n + i] = (float) layout.continentalness(i + 0.5, j + 0.5);
        // Plate worlds: continentalness is global (no enclosed-sea filling, which
        // would differ between neighbours); the ring is pinned to the blended
        // ground (PlateWorld.edgeHeight) so later region steps cannot move it.
        if (halo == null) fillEnclosedSeas(n, cont);
        else {
            fixed = new boolean[nn];
            for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) if (Halo.ring(n, i, j)) fixed[j * n + i] = true;
        }
        // Cliff coasts (Coast): which stretches of coast are cliff, from the
        // distance to the coast as continentalness draws it.
        boolean[] land0 = new boolean[nn];
        for (int k = 0; k < nn; k++) land0[k] = cont[k] > 0;
        float[] coastDist0 = Coast.signedDistance(n, land0);
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int k = j * n + i;
                long gi = (long) rx * n + i, gj = (long) rz * n + j;
                double c = cont[k];
                temp[k] = (float) ClimateModel.seaLevelTemperature(seed, s, gi + 0.5, gj + 0.5);
                if (c > 0) {
                    double u = layout.uplift(i + 0.5, j + 0.5, c);
                    uplift[k] = (float) u;
                    relief0[k] = (float) (170.0 * u);
                    // Initial terrain: a dome, so the first flow routing drains outwards.
                    // Low-uplift ground (the future lowlands) also gets bumps about
                    // 8 nodes across. Erosion carves every valley along the route
                    // the FIRST flow routing takes and can hardly change it later,
                    // so a smooth dome gives straight radial rivers. The bumps
                    // make the first routes wind (sinuosity of flat reaches 1.18
                    // -> 1.32); erosion then removes the bumps themselves.
                    double lowland = 1.0 - smoothstep(0.2, 0.6, u);
                    h[k] = (float) (1.0 + 45.0 * Math.min(1.0, c) + 5.0 * Noise.fbm(seed + 14, gi / 24.0, gj / 24.0, 4)
                        + lowland * 30.0 * Noise.fbm(seed + 16, gi / 8.0, gj / 8.0, 3));
                    if (h[k] < 0.3f) h[k] = 0.3f;
                } else {
                    double floor = pw != null ? pw.floorBase(gi, gj) : RegionLayout.oceanFloorBase(seed, gi, gj, s.deepOceans) * s.oceanDepth;
                    double d01 = smoothstep(0.02, 0.5, -c);          // shelf near the coast, deep further out
                    h[k] = (float) (-2.5 + (floor + 2.5) * d01);
                }
            }
        }

        // Which coasts are cliffs (after relief0: mountains behind a coast favour
        // cliffs there).
        float[] cliffField;
        if (pw == null) cliffField = Coast.cliffField(seed, s, layout, rx, rz, n, coastDist0, relief0);
        else {
            // Plate worlds: from the extended grid, which sees past the border, so neighbours agree.
            Extended ext = pw.eroded(rx, rz);
            cliffField = new float[nn];
            for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
                cliffField[j * n + i] = Extended.at(ext.cliff(), n, i, j);
                coastDist0[j * n + i] = Extended.at(ext.dist(), n, i, j);
            }
        }

        step("climate", rx, rz);
        // ---- 2. climate --------------------------------------------------------
        float[] humid = ClimateModel.humidity(seed, s, layout, cont, relief0);
        // Rain for the erosion (rivers and lakes get runoff instead, step 5; the
        // terrain was tuned with this and stays as it was).
        float[] precip = new float[nn];
        for (int k = 0; k < nn; k++) precip[k] = 0.35f + 1.3f * humid[k];

        step("erosion", rx, rz);
        // ---- 3. erosion --------------------------------------------------------
        // Plate worlds: each region is eroded on its grid extended by a margin
        // (erodeExtended, cached), and near a border the ground is the cross-fade
        // of the neighbours' results (PlateWorld.blendedBase): no seam, and no
        // border that drains or divides. The routing perturbation is hashed
        // from global node indices there, so overlapping grids route alike.
        long salt = pw != null ? Hash.of(seed, 0x504C4154L, 5L) | 1L : Hash.of(seed, rx, rz, 5L) | 1L;   // non-zero: enables routing perturbation
        long ox = pw != null ? (long) rx * n : Long.MIN_VALUE, oz = (long) rz * n;
        if (pw != null) {
            for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) h[j * n + i] = (float) pw.blendedBase((long) rx * n + i, (long) rz * n + j);
        } else Erosion.run(n, h, uplift, precip, EROSION_ITERATIONS, salt);
        // The ice age's glaciers (Glaciers): plate worlds carved them on the extended grid (erodeExtended).
        float[] iceFlow = null, iceCut = null, iceBase = null, iceExPad = null;   // the ground the ice was laid on (base blocks) and the ice, CARRY_R past the border (Glaciers.carry)
        final int cp = Glaciers.CARRY_R, cm = n + 2 * cp;
        Glaciers.Today iceEx = null;
        if ((s.glacialValleys || s.glaciers) && pw == null) {
            Glaciers.Result ice = Glaciers.carve(seed, s, n, h, cont, fixed, humid, (long) rx * n, (long) rz * n, salt, ox, oz);
            iceFlow = ice.flow();
            iceCut = ice.cut();
            iceEx = ice.ice();
            if (iceEx != null) {
                iceBase = new float[cm * cm];
                iceExPad = new float[cm * cm];
                java.util.Arrays.fill(iceBase, Float.NaN);
                for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
                    iceBase[(j + cp) * cm + i + cp] = h[j * n + i];
                    iceExPad[(j + cp) * cm + i + cp] = iceEx.ex()[j * n + i];
                }
            }
        } else if (s.glacialValleys || s.glaciers) {
            Extended ext = pw.eroded(rx, rz);
            if (ext.iceFlow() != null) {
                iceFlow = new float[nn];
                iceCut = new float[nn];
                for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
                    iceFlow[j * n + i] = Extended.at(ext.iceFlow(), n, i, j);
                    iceCut[j * n + i] = Extended.at(ext.iceCut(), n, i, j);
                }
                if (ext.iceEx() != null) {
                    float[] ex = new float[nn], sh = new float[nn];
                    iceBase = new float[cm * cm];
                    iceExPad = new float[cm * cm];
                    for (int j = -cp; j < n + cp; j++) for (int i = -cp; i < n + cp; i++) {
                        iceBase[(j + cp) * cm + i + cp] = Extended.at(ext.h(), n, i, j);
                        iceExPad[(j + cp) * cm + i + cp] = Extended.at(ext.iceEx().ex(), n, i, j);
                    }
                    for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
                        ex[j * n + i] = Extended.at(ext.iceEx().ex(), n, i, j);
                        sh[j * n + i] = Extended.at(ext.iceEx().sheet(), n, i, j);
                    }
                    iceEx = new Glaciers.Today(ex, sh, ext.iceEx().lines(), new int[0]);
                }
            }
        }
        // The ground the glaciers were laid on (Glaciers.finish: where it is dug lower later, the ice keeps its surface).
        // Cliff coasts (Coast): the land behind them stands high, a plateau
        // the rivers have cut canyons into. Added in step 4; the drainage as
        // the erosion left it says which nodes carry rivers.
        FlowField drain = FlowRouter.route(n, n, h, salt, null, ox, oz);
        FlowRouter.accumulate(drain, precip);
        // Plate worlds: the raise is already in the blended ground (erodeExtended).
        float[] coastRaise = pw != null ? new float[nn] : Coast.raise(seed, s, rx, rz, n, cont, coastDist0, cliffField, drain, h, relief0);

        step("shaping the ground", rx, rz);
        // ---- 4. shaping (all in base blocks, then scale) -----------------------
        // Plate worlds: volcanoes stand on the eroded ground (Volcanoes), so
        // rivers run off them and their craters and calderas hold lakes.
        Volcanoes.Field volc = pw != null ? new Volcanoes.Field(pw, rx, rz, n) : null;
        double cap = s.heightCapBase, knee = 0.72 * cap;
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int k = j * n + i;
                if (fixed != null && fixed[k]) { h[k] = halo.height(i, j); continue; }
                if (cont[k] <= 0) {
                    // Deep-sea nodes take the exact shared border formula (see Region).
                    // Sea floors stay above the world's bottom (WorldSettings.limitDepth).
                    if (cont[k] <= -0.5f) h[k] = pw != null ? pw.deepHeight((long) rx * n + i, (long) rz * n + j) : Region.borderHeight(seed, s, (long) rx * n + i, (long) rz * n + j);
                    else h[k] = (float) s.limitDepth(Coast.seaFloor(h[k], cliffField[k], coastDist0[k]) * s.yScale);   // deeper in front of cliffs
                    // A caldera's floor: its own, flattened as on land, whatever sea was there (PlateWorld.edgeHeight alike).
                    if (volc != null && volc.inCaldera(i, j)) h[k] = (float) s.limitDepth(volc.applySea(i, j, h[k] / s.yScale) * s.yScale);
                    else if (volc != null) h[k] += (float) (volc.node(i, j) * s.yScale);   // deep-sea nodes too (PlateWorld.edgeHeight alike)
                    continue;
                }
                // behind cliff coasts (Coast.raise); not in a fjord (land cut below the sea, Glaciers), which it would close
                double v = h[k] < 0 ? h[k] : h[k] + coastRaise[k];
                if (volc != null) v = volc.apply(i, j, v);
                double mush = layout.mushroomShape(i + 0.5, j + 0.5);
                if (!Double.isNaN(mush)) v = mush;               // a mushroom island: its own shape, not eroded land
                if (v > 30) v = 30 + (v - 30) * s.mountainHeight;
                // Plateau: everything above the terrace level is flattened to 25 %
                // (12 % until 2026-11-20: too flat, lakes on top came out as discs).
                // Valleys already cut below the level stay, and become canyons.
                double pm = layout.plateauMask(i + 0.5, j + 0.5);
                if (pm > 0) {
                    double level = layout.plateauLevel(i + 0.5, j + 0.5);
                    // Twice as rough in new worlds (WorldSettings.smallPlateaus; the
                    // user, 2026-11-26: "make plateaus about 2x less smooth", too
                    // much flat land round the mountains): flattened to 50 %, not 25 %.
                    double flat = s.smallPlateaus ? 0.5 : 0.75;
                    if (v > level) v = level + (v - level) * (1.0 - flat * pm);
                }
                // Soft cap: compress smoothly above the knee, never exceed the cap.
                if (v > knee) v = knee + (cap - knee) * (1.0 - StrictMath.exp(-(v - knee) / (cap - knee)));
                h[k] = (float) s.limitDepth(v * s.yScale);
                // A pocket (PlateWorld: an enclosed sea of the plates made low land) has the bed the network gives it (pocketDepth),
                // so its lake covers it: on the bowl at the sea's level, a lake at that level left only the dips of the ground's noise
                // wet, thousands of puddles (the user, 2026-12-06, seed -7574352630902412022 at -212 -8993). PlateWorld.edgeHeight alike.
                // Under what volcanoes build on it (PlateWorld.pocketBed: none where they bury it).
                if (s.inlandSeaLakes && pw != null && cont[k] == (float) PlateWorld.POCKET_CONT) {
                    double bed = pw.pocketBed((long) rx * n + i, (long) rz * n + j);
                    if (!Double.isNaN(bed)) h[k] = Math.min(h[k], (float) s.limitDepth(bed * s.yScale));
                }
            }
        }
        // The ground shaped, before the lake basins are dug (Glaciers.finish: the ice moves with it, not with the basins).
        final float[] iceShaped = iceEx != null ? h.clone() : null;

        step("wetness and lake basins", rx, rz);
        // ---- 5. wetness, lake basins -------------------------------------------
        // The erosion ran on precip. Rivers and lakes get what is left of the
        // rain after evaporation (runoff, by humidity and the warmth at the
        // node's own height), so how wet a place is decides how many creeks
        // start there, how fast rivers grow and how many lakes hold water and
        // how large; no biome is looked at. wetness = runoff over the land's
        // mean (1 = an average place); evaporation = what open water loses
        // beyond the rain falling on it (0 where rain makes up for it).
        float[] runoff = new float[nn], wetness = new float[nn], evaporation = new float[nn];
        for (int k = 0; k < nn; k++) {
            double t = temp[k] - WorldModel.altitudeCooling(Math.max(0, h[k]) / s.yScale);
            double rain = rain(humid[k]), demand = evaporationDemand(t);
            runoff[k] = (float) runoff(rain, demand);
            wetness[k] = (float) (runoff[k] / RUNOFF_MEAN);
            evaporation[k] = (float) lakeEvaporation(RUNOFF_SCALE * Math.max(0, demand - rain));
        }
        // No water starts on an active volcano (the user, 2026-12-03: "dont let bodies of
        // water start from active volcanoes"): no runoff on its cone, so no creek begins
        // and no lake fills there (lava has the crater). Calderas keep their lakes.
        if (pw != null) {
            java.util.List<Volcanoes.Volcano> act = activeCones(pw, (long) rx * n - INFLOW_REACH, (long) rz * n - INFLOW_REACH, (long) rx * n + n + INFLOW_REACH, (long) rz * n + n + INFLOW_REACH);
            if (!act.isEmpty()) for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
                if (onActiveCone(act, (long) rx * n + i + 0.5, (long) rz * n + j + 0.5)) { int k = j * n + i; runoff[k] = 0; wetness[k] = 0; }
            }
        }        FlowField pre = FlowRouter.route(n, n, h, salt, null, ox, oz);
        FlowRouter.accumulate(pre, runoff);
        digLakeBasins(seed, s, rx, rz, n, h, pre, FlowRouter.accumulated(pre, null), evaporation);
        // The deltas see the rivers coming in over the border too (inflowOverBorder, as the
        // network gets them): routed over this region alone, a river from a neighbour entered
        // as a trickle, and a river 60 blocks wide at its mouth got no delta (the user,
        // 2026-12-19, seed 8103489520678598955 at -10407 -14890).
        if (pw != null) {
            float[] rr = new float[nn];
            for (int k = 0; k < nn; k++) rr[k] = (float) (runoff[k] * s.rivers.riverWater);
            float[] in = inflowOverBorder(pw, s, rx, rz, n, 0, h, rr, salt);
            float[] withIn = runoff.clone();
            for (int k = 0; k < nn; k++) withIn[k] += (float) (in[k] / s.rivers.riverWater);
            FlowRouter.accumulate(pre, withIn);
        }
        // River deltas: land added in front of big river mouths (Deltas), before
        // the final routing, which then carries the rivers across it.
        byte[] deltaKind = new byte[nn], deltaZone = new byte[nn];
        java.util.List<Deltas.Built> deltas = Deltas.build(seed, s, rx, rz, n, h, cont, cliffField, pre, deltaKind, deltaZone);
        // Every sea node next to land really sea, so no river ends in land (Coast).
        Coast.clearSea(seed, s, rx, rz, n, cont, h, halo);
        // The ring again: lakes, deltas and clearSea must not move it.
        if (halo != null) for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) if (fixed[j * n + i]) h[j * n + i] = halo.height(i, j);

        // ---- 6. final hydrology ------------------------------------------------
        // (Lakes in natural hollows away from rivers: RiverRasterizer "depression lakes".)
        // The rivers' water: the runoff times RiverParams.riverWater (the land
        // wetter for the rivers; the lakes above were made from the plain runoff).
        float[] riverRunoff = new float[nn];
        for (int k = 0; k < nn; k++) riverRunoff[k] = (float) (runoff[k] * s.rivers.riverWater);
        // No creeks start on a delta (the user, 2026-12-19): its land adds no water, only the
        // rivers crossing it (and their channels) flow there.
        for (int k = 0; k < nn; k++) if (deltaKind[k] != 0 && h[k] >= 0) riverRunoff[k] = 0;
        // Nor on a beach (the user, 2026-12-20: "or creeks starting on beaches"): low land (beach height,
        // WorldModel.BEACH_TOP) within BEACH_DRY nodes of the sea. Creeks from inland still cross it.
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
            int k = j * n + i;
            if (h[k] < 0 || h[k] >= WorldModel.BEACH_TOP * s.yScale || riverRunoff[k] == 0) continue;
            boolean sea = false;
            for (int dj = -BEACH_DRY; dj <= BEACH_DRY && !sea; dj++) for (int di = -BEACH_DRY; di <= BEACH_DRY && !sea; di++) {
                int ii = i + di, jj = j + dj;
                sea = ii >= 0 && jj >= 0 && ii < n && jj < n && h[jj * n + ii] < 0;
            }
            if (sea) riverRunoff[k] = 0;
        }
        FlowField flow = FlowRouter.route(n, n, h, salt, null, ox, oz);
        FlowRouter.accumulate(flow, riverRunoff);
        // Plate worlds: the water coming in over each border node from beyond
        // (inflowOverBorder: estimated from the shared edge formula). A network
        // routed over this region as an outer neighbour takes it where this
        // region's border is the edge of that routing (network).
        float[] inflow = pw != null ? inflowOverBorder(pw, s, rx, rz, n, 0, h, riverRunoff, salt) : null;
        // The ground the rasterizer will start from (Region.smoothHeight: the
        // B-spline with the cliff faces, Coast), so river levels are fitted
        // under its banks, and a stream reaching a cliff falls off its edge.
        final double cell = s.cellSize();
        // Plate worlds: the coast is seen COAST_MARGIN nodes past the border
        // (Coast.build), its character there from the extended erosion grid and
        // the ground from the shared edge formula, so both regions at a border
        // draw the same cliff faces and they run on across it. (Until 2026-12-05
        // faces faded out from 10 to 4 nodes before every border.)
        Coast coast;
        if (pw != null) {
            Extended ext = pw.eroded(rx, rz);
            int N = n + 2 * COAST_MARGIN, w = n + 2 * MARGIN;
            float[] fieldE = new float[N * N], ec = ext.cliff();
            for (int J = 0; J < N; J++) for (int I = 0; I < N; I++)
                fieldE[J * N + I] = ec[(J - COAST_MARGIN + MARGIN) * w + I - COAST_MARGIN + MARGIN];
            coast = Coast.build(seed, s, rx, rz, n, h, cliffField, flow, halo, COAST_MARGIN, fieldE, pw::edgeHeight);
        } else coast = Coast.build(seed, s, rx, rz, n, h, cliffField, flow, halo);
        coast.volcanoes = volc;                                  // the volcanoes' fine part in the ground (Volcanoes.Field.residual)
        java.util.List<double[]> fingers = new java.util.ArrayList<>();
        for (Deltas.Built d : deltas) fingers.addAll(d.fingers());
        return new Ground(rx, rz, layout, halo, fixed, cont, h, temp, humid, riverRunoff, wetness, evaporation, flow, inflow, coast, volc,
            fingers, deltas, deltaKind, deltaZone, salt, iceFlow, iceCut, iceEx, iceBase, iceExPad, iceShaped);
    }

    /** Step 6: the river network of region g (around: the grounds of it and its 8 neighbours, [dz + 1][dx + 1]; plate worlds only). */
    private static Region network(long seed, WorldSettings s, PlateWorld pw, Ground g, Ground[][] around) {
        int n = s.regionCells, nn = n * n, rx = g.rx(), rz = g.rz();
        step("rivers and lakes", rx, rz);
        final double cell = s.cellSize();
        float[] h = g.h(), cont = g.cont(), riverRunoff = g.riverRunoff(), wetness = g.wetness(), evaporation = g.evaporation();
        Halo halo = g.halo();
        boolean[] fixed = g.fixed();
        RegionLayout layout = g.layout();
        Coast coast = g.coast();
        FlowField flow = g.flow();
        long salt = g.salt();
        float[] temp = g.temp(), humid = g.humid();
        byte[] deltaKind = g.deltaKind(), deltaZone = g.deltaZone();
        java.util.List<Deltas.Built> deltas = g.deltas();
        Volcanoes.Field volc = g.volc();
        java.util.List<double[]> fingers = new java.util.ArrayList<>();
        for (double[] f : g.fingers()) fingers.add(f.clone());                // shifted below: the Ground is shared
        RiverNetwork net;
        int ap = 0;
        if (pw == null) {
            net = new RiverNetwork(flow, h, cell, Hash.of(seed, rx, rz, 7L), s.rivers,
                (lx, lz) -> coast.ground(lx / cell - 0.5, lz / cell - 0.5), wetness, evaporation, fingers.toArray(new double[0][]));
        } else {
            // Plate worlds: the network covers the region and an APRON of nodes
            // round it, the neighbours' own ground, rain and coast (their Ground),
            // so near a border both networks route, size and level the rivers
            // from the same numbers (and global hashing), and a river crossing
            // it is drawn alike from both sides. Until 2026-12-03 the apron was
            // 2 nodes of the shared edge formula with this region's rain (the
            // user: "the rivers arent connecting properly through region
            // borders": a third of the edges there differed, rivers ended in a
            // wall).
            //
            // The water itself is routed over the region and all 8 neighbours
            // (3n x 3n nodes, their Grounds), and the network's grid is a window
            // of that routing: a lake or a river near a border gets the same
            // level, course and discharge in both regions' routings unless what
            // decides it lies more than a region away. Rivers from beyond the 3 x 3
            // come in as the outer neighbours estimate them (Ground.inflow).
            // Rejected (2026-12-03), each measured with both regions drawing the
            // chunks along 4 borders: routing only the window, its edge an
            // outlet, with the water entering it from the neighbour's own routing
            // (a lake or a river along the window's edge drained over it: a
            // large lake straddling a border stood 6 blocks lower on one side,
            // seed 2026 at -4096 32100, and a river came out a third as wide);
            // closing that edge where the neighbour's routing runs inwards
            // (hollows there filled to lakes the neighbour does not have).
            ap = APRON;
            int w = n + 2 * ap, ww = w * w, b = 3 * n;
            float[] hw = new float[ww], wet = new float[ww], ev = new float[ww];
            for (int j = 0; j < w; j++) for (int i = 0; i < w; i++) {
                int li = i - ap, lj = j - ap, k = j * w + i;
                int dx = li < 0 ? -1 : li >= n ? 1 : 0, dz = lj < 0 ? -1 : lj >= n ? 1 : 0, c = (lj - dz * n) * n + li - dx * n;
                Ground o = around[dz + 1][dx + 1];
                hw[k] = o.h()[c];
                // An enclosed sea (PlateWorld.pocketCont): routed as the low land of its bowl, but as
                // deep as it is for the network, which then sees a hollow deep enough to be a lake.
                if (s.inlandSeaLakes && pw != null && o.cont()[c] == (float) PlateWorld.POCKET_CONT) {
                    double bed = pw.pocketBed((long) rx * n + li, (long) rz * n + lj);
                    if (!Double.isNaN(bed)) hw[k] = (float) bed;
                }
                wet[k] = o.wetness()[c];
                ev[k] = o.evaporation()[c];
            }
            float[] hb = new float[b * b], rb = new float[b * b];
            boolean[] closed = new boolean[b * b];
            for (int j = 0; j < b; j++) for (int i = 0; i < b; i++) {
                Ground o = around[j / n][i / n];
                int c = (j % n) * n + i % n, k = j * b + i;
                hb[k] = o.h()[c];
                rb[k] = o.riverRunoff()[c];
                // The block's outer edge: rivers coming in from beyond it.
                if ((i == 0 || j == 0 || i == b - 1 || j == b - 1) && o.inflow()[c] > 0) { rb[k] += o.inflow()[c]; closed[k] = true; }
            }
            if (s.inlandSeaLakes && pw != null) {
                boolean[] pocketB = new boolean[b * b];
                for (int j = 0; j < b; j++) for (int i = 0; i < b; i++) {
                    Ground o = around[j / n][i / n];
                    int c = (j % n) * n + i % n;
                    if (o.cont()[c] == (float) PlateWorld.POCKET_CONT && !Double.isNaN(pw.pocketBed((long) (rx - 1) * n + i, (long) (rz - 1) * n + j))) pocketB[j * b + i] = true;
                }
                enclosedSeasAsLand(hb, b, pocketB);
            }
            FlowField fb = FlowRouter.route(b, b, hb, salt, closed, (long) (rx - 1) * n, (long) (rz - 1) * n);
            FlowRouter.accumulate(fb, rb);
            FlowField fw = FlowRouter.crop(fb, n - ap, n - ap, w, w);
            double[][] fs = fingers.toArray(new double[0][]);
            // Only the points move (Deltas.Built: x0 z0 x1 z1 share kind; a braid's
            // lane, kind 2: its head at 0-1, its points from 7). Every entry was
            // shifted until 2026-12-04: share and kind too, so talons and braids
            // were drawn as plain claws.
            for (double[] fg : fs) {
                boolean lane = fg.length > 5 && (fg[5] == 2 || fg[5] == 3);
                for (int q = 0; q < fg.length; q++) if (lane ? q < 2 || q >= 7 : q < 4) fg[q] += ap * cell;
            }
            final int apf = ap;
            // The ground past the border is the neighbour's (its coast and cliff faces), where its own region draws it.
            net = new RiverNetwork(fw, hw, cell, Hash.of(seed, 0x504C4154L, 7L), s.rivers, (lx, lz) -> {
                double u = lx / cell - 0.5 - apf, v = lz / cell - 0.5 - apf;
                int dx = u < -0.5 ? -1 : u >= n - 0.5 ? 1 : 0, dz = v < -0.5 ? -1 : v >= n - 0.5 ? 1 : 0;
                return around[dz + 1][dx + 1].coast().ground(u - dx * n, v - dz * n);
            }, wet, ev, fs, (long) rx * n - ap, (long) rz * n - ap, craterLakes(pw, rx, rz, n, ap));
            // The lakes' moisture, for the biomes (ClimateModel.withLakes; the window reaches far enough past the border).
            humid = ClimateModel.withLakes(s, layout, humid, cont, n, net.lakeId, w, ap);
        }

        float[] relief = new float[nn];
        for (int j = 1; j < n - 1; j++) {
            for (int i = 1; i < n - 1; i++) {
                int k = j * n + i;
                if (cont[k] <= 0) continue;                      // sea nodes keep 0: border consistency
                float m = 0;
                for (int dj = -1; dj <= 1; dj++)
                    for (int di = -1; di <= 1; di++) m = Math.max(m, Math.abs(h[k] - h[k + dj * n + di]));
                relief[k] = m;
            }
        }
        if (halo != null) for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) if (fixed[j * n + i]) relief[j * n + i] = halo.relief(i, j);
        float[] mushroom = new float[nn];
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) mushroom[j * n + i] = (float) layout.mushroomMask(i + 0.5, j + 0.5);
        Coast built = coast.withMouths(net, ap);
        built.volcanoes = volc;
        Region region = new Region(seed, s, rx, rz, h, cont, temp, humid, relief, net, layout.type, built, mushroom, deltaKind, deltaZone, deltas, halo, ap);
        region.volcanoes = volc;
        region.iceFlow = g.iceFlow();
        region.iceCut = g.iceCut();
        if (g.iceEx() != null) {
            // The shaped ground CARRY_R past the border: the neighbours' (their dug ground where they kept none).
            final int cp = Glaciers.CARRY_R, cm = n + 2 * cp;
            float[] shapedPad = new float[cm * cm];
            java.util.Arrays.fill(shapedPad, Float.NaN);
            for (int j = -cp; j < n + cp; j++) for (int i = -cp; i < n + cp; i++) {
                int dx = i < 0 ? -1 : i >= n ? 1 : 0, dz = j < 0 ? -1 : j >= n ? 1 : 0;
                Ground o = dx == 0 && dz == 0 ? g : around != null ? around[dz + 1][dx + 1] : null;
                if (o == null) continue;
                float[] src = o.iceShaped() != null ? o.iceShaped() : o.h();
                shapedPad[(j + cp) * cm + i + cp] = src[(j - dz * n) * n + i - dx * n];
            }
            Glaciers.Final fin = Glaciers.finish(g.iceEx().ex(), g.iceEx().sheet(), h, g.iceBase(), g.iceExPad(), shapedPad, s.yScale, g.cont(), n);   // against the final coast and ground
            region.iceEx = fin.ex();
            region.iceBerg = fin.berg();
            region.iceLines = Glaciers.linesNear(g.iceEx().lines(), (long) g.rx() * n, (long) g.rz() * n, n);
        }
        if (around != null) {
            region.around = new float[3][3][];
            for (int dz = 0; dz < 3; dz++) for (int dx = 0; dx < 3; dx++) region.around[dz][dx] = around[dz][dx].h();
        }
        return region;
    }

    /**
     * Plate worlds: nodes of the neighbours' ground round the region that its
     * river network also covers (the network's levels, banks and curves near
     * a border are worked out along the river on both sides of it). Measured
     * with both regions drawing the chunks either side of 4 borders (seed
     * 12345 regions -2..-1 x -1..0; inland water columns within 8 blocks that
     * only one of them draws / where their levels differ), while the routing
     * was still the network's grid alone: apron 2 63 % / 9 %, 16 43 % / 14 %,
     * 32 16 % / 8 %, 48 9 % / 0.1 %, 64 4 % / 0.1 %. With the routing over the
     * 3 x 3 regions and the curves hashed globally (RiverNetwork.key,
     * FlowField.parity): 0.5 % / 0 on that and two areas of seed 2026, the
     * rest a shore column a block higher on one side.
     */
    static final int APRON = 64;

    /** Plate worlds: how far past its border a region sees the coast (Coast.build), nodes. */
    static final int COAST_MARGIN = 8;

    /** Plate worlds: margin of the extended erosion grid, nodes (PlateWorld.BLEND must stay well inside it). */
    static final int MARGIN = 64;

    /**
     * Plate worlds: the erosion of region (rx, rz) on its grid extended by
     * MARGIN nodes on every side, base blocks (sea below 0, not eroded). Its
     * outer EDGE_RING rows are pinned to the continent's macro ground, so
     * whatever the erosion does at that edge (valleys, divides) lies at least
     * MARGIN - BLEND nodes away from any node that is used. Every input is a
     * global function and the routing perturbation is hashed from global
     * indices, so the overlaps of neighbouring grids are much alike, and what
     * differs is cross-faded (PlateWorld.blendedBase).
     */
    static Extended erodeExtended(long seed, WorldSettings s, PlateWorld pw, int rx, int rz) {
        int n = s.regionCells, w = n + 2 * MARGIN, ww = w * w;
        RegionLayout layout = new RegionLayout(seed, rx, rz, n, pw);
        float[] cont = new float[ww], h = new float[ww], uplift = new float[ww], relief0 = new float[ww];
        boolean[] fixed = new boolean[ww];
        // Rows in parallel, each node from one sample of the plates (continentalness,
        // uplift and the sea floor sampled them a node apiece until 2026-12-04; the
        // user: "speed up /resonic map again"). Every node is its own, so the result
        // does not depend on the order.
        java.util.stream.IntStream.range(0, w).parallel().forEach(j -> {
            Plates.Sample smp = new Plates.Sample();
            for (int i = 0; i < w; i++) {
                int k = j * w + i, li = i - MARGIN, lj = j - MARGIN;
                long gi = (long) rx * n + li, gj = (long) rz * n + lj;
                double c = layout.continentalness(li + 0.5, lj + 0.5, smp);
                cont[k] = (float) c;
                if (c > 0 && c == PlateWorld.POCKET_CONT && pw.isPocket(gi, gj)) {
                    // An enclosed sea (PlateWorld.pocketCont): a shallow bowl under the
                    // lowest land, kept as it is by the erosion, so it stays a hollow.
                    fixed[k] = true;
                    h[k] = (float) pw.pocketFloor(gi, gj);
                } else if (c > 0) {
                    double u = layout.uplift(li + 0.5, lj + 0.5, c, smp);
                    uplift[k] = (float) u;
                    relief0[k] = (float) (170.0 * u);
                    double lowland = 1.0 - smoothstep(0.2, 0.6, u);
                    h[k] = (float) Math.max(0.3, 1.0 + 45.0 * Math.min(1.0, c) + 5.0 * Noise.fbm(seed + 14, gi / 24.0, gj / 24.0, 4)
                        + lowland * 30.0 * Noise.fbm(seed + 16, gi / 8.0, gj / 8.0, 3));
                    if (Math.min(Math.min(i, j), Math.min(w - 1 - i, w - 1 - j)) < PlateWorld.EDGE_RING) {
                        fixed[k] = true;
                        h[k] = (float) pw.macroBase(gi, gj);
                    }
                } else {
                    double floor = pw.floorBase(gi, gj, smp);
                    h[k] = (float) (-2.5 + (floor + 2.5) * smoothstep(0.02, 0.5, -c));
                }
            }
        });
        float[] humid = ClimateModel.humidity(seed, s, layout, cont, relief0, w, MARGIN);
        float[] precip = new float[ww];
        for (int k = 0; k < ww; k++) precip[k] = 0.35f + 1.3f * humid[k];
        long salt = Hash.of(seed, 0x504C4154L, 5L) | 1L;
        Erosion.run(w, h, uplift, precip, EROSION_ITERATIONS, salt, 1.0, fixed, null, (long) rx * n - MARGIN, (long) rz * n - MARGIN);
        // Cliff coasts and the plateau raised behind them (Coast), here on the
        // extended grid so they are blended across borders like the erosion
        // (computed by each region alone and faded out at its border, the raise
        // tilted the ground towards the border and drew rivers along it).
        boolean[] land0 = new boolean[ww];
        for (int k = 0; k < ww; k++) land0[k] = cont[k] > 0;
        float[] dist = Coast.signedDistance(w, land0);
        float[] cliff = Coast.cliffField(seed, s, layout, rx, rz, w, dist, relief0, MARGIN, n);
        FlowField drain = FlowRouter.route(w, w, h, salt, null, (long) rx * n - MARGIN, (long) rz * n - MARGIN);
        FlowRouter.accumulate(drain, precip);
        float[] raise = Coast.raise(seed, s, rx, rz, w, cont, dist, cliff, drain, h, relief0, MARGIN, n, pw);
        for (int k = 0; k < ww; k++) if (cont[k] > 0 && !fixed[k]) h[k] += raise[k];
        // The ice age's glaciers grind the river valleys into U shapes and cut the fjords (Glaciers): here so
        // neighbours carve alike, and after the cliff coasts' raise, so fjords cut through those plateaus too.
        Glaciers.Result ice = s.glacialValleys || s.glaciers ? Glaciers.carve(seed, s, w, h, cont, fixed, humid, (long) rx * n - MARGIN, (long) rz * n - MARGIN,
            salt, (long) rx * n - MARGIN, (long) rz * n - MARGIN) : null;
        return new Extended(h, cliff, dist, ice == null ? null : ice.flow(), ice == null ? null : ice.cut(), ice == null ? null : ice.ice());
    }

    /** erodeExtended: ground with the cliff-coast raise (base blocks), cliff field and coast distance, all on the extended grid. */
    record Extended(float[] h, float[] cliff, float[] dist, float[] iceFlow, float[] iceCut, Glaciers.Today iceEx) {
        /** Region node (i, j) of an extended array. */
        static float at(float[] a, int n, int i, int j) { return a[(j + MARGIN) * (n + 2 * MARGIN) + i + MARGIN]; }
    }

    /** Plate worlds: how far past the border inflowOverBorder routes the neighbours' ground, nodes. */
    static final int INFLOW_REACH = 48;
    /** ... and the smallest macro discharge (cells) fed in at that window's edge. */
    static final double INFLOW_MACRO_MIN = 4;

    /**
     * Plate worlds: the water each border node of region (rx, rz) receives from
     * beyond the border, in the units of riverRunoff. The region's final
     * ground is routed together with the neighbours' ground (edgeHeight) in a
     * window INFLOW_REACH nodes wider on every side, with the same global
     * perturbation; the neighbours' nodes get the runoff of the nearest node
     * of the region, and where the continent's macro drainage enters the
     * window from further away, its discharge comes in at the window's edge.
     * What then flows from a node outside the region into one inside is that
     * node's inflow.
     */
    /** Active volcanoes (not calderas) whose cones meet the box of global nodes [gi0, gi1] x [gj0, gj1]. */
    static java.util.List<Volcanoes.Volcano> activeCones(PlateWorld pw, long gi0, long gj0, long gi1, long gj1) {
        java.util.List<Volcanoes.Volcano> out = new java.util.ArrayList<>();
        for (Volcanoes.Volcano v : pw.volcanoes.near(gi0, gj0, gi1, gj1)) if (v.active && v.kind != Volcanoes.CALDERA) out.add(v);
        return out;
    }

    /** True if global node point (gx, gz) is on the cone of one of the active volcanoes act. */
    static boolean onActiveCone(java.util.List<Volcanoes.Volcano> act, double gx, double gz) {
        for (Volcanoes.Volcano v : act) {
            double r = v.reach();
            if (Math.abs(gx - v.x) < r && Math.abs(gz - v.z) < r && v.rr(gx, gz) < 1.0) return true;
        }
        return false;
    }

    static float[] inflowOverBorder(PlateWorld pw, WorldSettings s, int rx, int rz, int n, int ap, float[] h, float[] riverRunoff, long salt) {
        // h, riverRunoff: the inner grid (the region and its apron), m nodes wide.
        int m = n + 2 * ap, R = INFLOW_REACH, w = n + 2 * R, ww = w * w;
        float[] wh = new float[ww], wr = new float[ww];
        java.util.List<Volcanoes.Volcano> act = activeCones(pw, (long) rx * n - R, (long) rz * n - R, (long) rx * n + n + R, (long) rz * n + n + R);
        double perNode = 0;
        int land = 0;
        for (int k = 0; k < m * m; k++) if (h[k] >= 0) { perNode += riverRunoff[k]; land++; }
        perNode = land > 0 ? perNode / land : 1;
        for (int j = 0; j < w; j++) {
            for (int i = 0; i < w; i++) {
                int li = i - R + ap, lj = j - R + ap, k = j * w + i;        // index in the inner grid
                boolean own = li >= 0 && lj >= 0 && li < m && lj < m;
                if (own) {
                    wh[k] = h[lj * m + li];
                    wr[k] = riverRunoff[lj * m + li];
                } else {
                    long gi = (long) rx * n + i - R, gj = (long) rz * n + j - R;
                    wh[k] = pw.edgeHeight(gi, gj);
                    int ci = Math.max(0, Math.min(m - 1, li)), cj = Math.max(0, Math.min(m - 1, lj));
                    wr[k] = riverRunoff[cj * m + ci];
                    if (!act.isEmpty() && onActiveCone(act, gi + 0.5, gj + 0.5)) wr[k] = 0;   // no water from active volcanoes beyond the border either
                    // The window's edge: rivers of the macro drainage coming in from beyond it.
                    if ((i == 0 || j == 0 || i == w - 1 || j == w - 1) && wh[k] >= 0 && (gi % Continent.CELL + Continent.CELL) % Continent.CELL == Continent.CELL / 2
                        && (gj % Continent.CELL + Continent.CELL) % Continent.CELL == Continent.CELL / 2) {
                        long a = Math.floorDiv(gi, Continent.CELL), b = Math.floorDiv(gj, Continent.CELL);
                        Continent c = pw.continentAt(a, b);
                        double q = c == null ? 0 : c.dischargeAt(a, b);
                        long[] to = c == null ? null : c.receiverOf(a, b);
                        // Only where the macro drainage heads into the window.
                        boolean inward = to != null && to[0] * Continent.CELL + Continent.CELL / 2 - ((long) rx * n - R) > 0
                            && to[0] * Continent.CELL + Continent.CELL / 2 - ((long) rx * n - R) < w - 1
                            && to[1] * Continent.CELL + Continent.CELL / 2 - ((long) rz * n - R) > 0
                            && to[1] * Continent.CELL + Continent.CELL / 2 - ((long) rz * n - R) < w - 1;
                        if (inward && q >= INFLOW_MACRO_MIN) wr[k] += (float) (q * Continent.CELL * Continent.CELL * perNode);
                    }
                }
            }
        }
        FlowField f = FlowRouter.route(w, w, wh, salt, null, (long) rx * n - R, (long) rz * n - R);
        FlowRouter.accumulate(f, wr);
        float[] in = new float[m * m];
        for (int k = 0; k < ww; k++) {
            int r = f.receiver[k];
            if (r < 0 || wh[k] < 0) continue;
            int li = k % w - R + ap, lj = k / w - R + ap, ri = r % w - R + ap, rj = r / w - R + ap;
            boolean own = li >= 0 && lj >= 0 && li < m && lj < m, rOwn = ri >= 0 && rj >= 0 && ri < m && rj < m;
            if (!own && rOwn && h[rj * m + ri] >= 0) in[rj * m + ri] += f.discharge[k];
        }
        return in;
    }

    /**
     * Plate worlds: land that cannot reach the sea or an outlet inside the
     * region (the flood never gets there; FlowRouter would take it for sea)
     * gets its border nodes back as outlets. Happens where the macro grid
     * drains a patch differently from the region's own ground.
     */
    private static void openTrappedBorders(int n, float[] h, long salt, boolean[] noOutlet, double[] inflow) {
        for (int round = 0; round < 3; round++) {
            FlowField f = FlowRouter.route(n, n, h, salt, noOutlet);
            boolean opened = false;
            for (int k = 0; k < n * n; k++) {
                if (h[k] < 0 || !f.isOcean(k) || !noOutlet[k] || inflow[k] > 0) continue;
                int i = k % n, j = k / n;
                if (i == 0 || j == 0 || i == n - 1 || j == n - 1) { noOutlet[k] = false; opened = true; }
            }
            if (!opened) return;
        }
    }


    /** Enclosed sea pockets with fewer nodes than this become land. */
    static final int MIN_INLAND_SEA_NODES = 400;

    /**
     * Coastline noise can push continentalness below 0 in a patch that is
     * surrounded by land. The flow router treats every sea node as a place
     * where rivers end, so such a patch became a pond at sea level that
     * swallowed any river reaching it ("huge river ends in a small lake").
     * Small enclosed patches are turned into low land here; rivers then cross
     * them like any other lowland. Large ones stay as inland seas.
     *
     * "Enclosed" = not connected to the region border through sea nodes
     * (8 neighbours). The border ring is always sea (border rule).
     */
    private static void fillEnclosedSeas(int n, float[] cont) {
        int nn = n * n;
        boolean[] seen = new boolean[nn];
        int[] queue = new int[nn];          // breadth-first list; after a flood it holds the members
        // Pass 0 floods the open sea from the border ring. Pass 1 floods every
        // sea patch that is left, one at a time, and converts the small ones.
        for (int pass = 0; pass < 2; pass++) {
            for (int c0 = 0; c0 < nn; c0++) {
                if (cont[c0] > 0 || seen[c0]) continue;
                int i0 = c0 % n, j0 = c0 / n;
                if (pass == 0 && !(i0 == 0 || j0 == 0 || i0 == n - 1 || j0 == n - 1)) continue;
                int head = 0, tail = 0;
                queue[tail++] = c0;
                seen[c0] = true;
                while (head < tail) {
                    int c = queue[head++];
                    int ci = c % n, cj = c / n;
                    for (int k = 0; k < 8; k++) {
                        int ni = ci + FlowRouterDirs.DX[k], nj = cj + FlowRouterDirs.DZ[k];
                        if (ni < 0 || nj < 0 || ni >= n || nj >= n) continue;
                        int nb = nj * n + ni;
                        if (cont[nb] > 0 || seen[nb]) continue;
                        seen[nb] = true;
                        queue[tail++] = nb;
                    }
                }
                if (pass == 1 && tail < MIN_INLAND_SEA_NODES) {
                    for (int q = 0; q < tail; q++) cont[queue[q]] = 0.02f;   // just above the coast value: low, flat land
                }
            }
        }
    }

    /**
     * Plate worlds with WorldSettings.inlandSeaLakes: the sea patches of the
     * river network's routing block (3 x 3 regions, b x b nodes) that do not
     * reach its edge are routed as land at sea level (0), so they are no
     * longer where rivers end but hollows the network fills as lakes from its
     * own terrain (which keeps their real floor) and spills over the lowest
     * rim towards the sea. The rasterizer keeps them lakes where their floor is
     * under the sea's level (RiverParams.lakesOverSea), and the biome follows
     * the water (WorldModel: lake water over a sea floor is land). The user,
     * 2026-12-04: "i keep seeing very large river basins flow into a tiny
     * ocean, avoid placing oceans at all in land so they can treated as the sea
     * level lakes they are and fill up and perhaps overflow apropriately".
     * PlateWorld's pockets make the plates' own enclosed seas low land before
     * erosion; this catches what is left: lagoons cut off by coasts and
     * deltas, and seas too deep for a pocket. A patch is judged in the whole
     * block, so the regions beside it, whose blocks overlap two thirds of it,
     * judge it alike unless it reaches past them. Patches over ENCLOSED_CAP
     * nodes stay sea.
     */
    static final int ENCLOSED_CAP = 30000;
    /** Beach land within this many nodes of the sea starts no creek (final hydrology). */
    static final int BEACH_DRY = 2;

    /**
     * The nodes of the network's window (region plus ap nodes round it, w x w)
     * in the floor of an impact crater on land (Volcanoes.levelOf at or over the
     * sea; its flatWeight over 0), or null if none: the network keeps any
     * hollow holding them as a lake (RiverNetwork keepLakes). A crater drains
     * nothing but its own floor, so the water balance dried most of them out,
     * and inland bowls under the sea's level were left as sea (the user,
     * 2026-12-05: "make them crater lakes"). They fill to the lowest point of
     * the rim as other lakes do, so their water stands over the sea's level and
     * the biome follows the water (WorldModel: lake water over a sea floor is
     * land); enclosedSeasAsLand already routes such a bowl as a hollow.
     */
    static boolean[] craterLakes(PlateWorld pw, int rx, int rz, int n, int ap) {
        int w = n + 2 * ap;
        long gi0 = (long) rx * n - ap, gj0 = (long) rz * n - ap;
        java.util.List<Volcanoes.Volcano> imp = new java.util.ArrayList<>();
        for (Volcanoes.Volcano v : pw.volcanoes.near(gi0, gj0, gi0 + w, gj0 + w)) {
            if (v.kind == Volcanoes.IMPACT && pw.volcanoes.levelOf(v) >= 0) imp.add(v);
        }
        if (imp.isEmpty()) return null;
        boolean[] keep = new boolean[w * w];
        for (Volcanoes.Volcano v : imp) {
            int r = (int) Math.ceil(v.radius * 1.1) + 1;
            long ci = (long) Math.floor(v.x), cj = (long) Math.floor(v.z);
            for (long gj = cj - r; gj <= cj + r; gj++) {
                if (gj < gj0 || gj >= gj0 + w) continue;
                for (long gi = ci - r; gi <= ci + r; gi++) {
                    if (gi < gi0 || gi >= gi0 + w) continue;
                    if (v.flatWeight(gi + 0.5, gj + 0.5) > 0) keep[(int) ((gj - gj0) * w + gi - gi0)] = true;
                }
            }
        }
        return keep;
    }

    /**
     * Each enclosed sea (and each PlateWorld pocket) gets its outlet cut down
     * through the lowest point of its rim, by at most OUTLET_CUT blocks (not a patch under OUTLET_MIN nodes whose rim is higher than that: hollows in the hills; the way
     * out reaches the sea inside the block), so the
     * lake stands near the sea's level as the sea did, not at the rim. Filled
     * to the rim (up to +7 in flat lowlands), a lake of thousands of nodes
     * drowned every river valley round it below that height into ragged arms
     * (the user, 2026-12-05, seed -8545385129670114422 at 2272 -1377: "so many
     * rivers look very ragged ... growing in size by filling in surrounding
     * terrain"). The cut is made in the routing block only: the outlet river
     * runs at the lowered level and the rasterizer cuts its channel into the
     * ground there.
     */
    static final float OUTLET_CUT = 10f;
    static final int OUTLET_MIN = 100;

    static void enclosedSeasAsLand(float[] h, int b, boolean[] pocket) {
        int nn = b * b;
        boolean[] seen = new boolean[nn];
        int[] queue = new int[nn];
        int[] stamp = new int[nn], parent = new int[nn];
        float[] best = new float[nn];
        int round = 0;
        for (int c0 = 0; c0 < nn; c0++) {
            boolean in0 = h[c0] < 0 || (pocket != null && pocket[c0]);
            if (!in0 || seen[c0]) continue;
            int head = 0, tail = 0;
            boolean edge = false, sea = false;
            queue[tail++] = c0;
            seen[c0] = true;
            while (head < tail) {
                int c = queue[head++], ci = c % b, cj = c / b;
                if (ci == 0 || cj == 0 || ci == b - 1 || cj == b - 1) edge = true;
                if (h[c] < 0) sea = true;
                for (int k = 0; k < 8; k++) {
                    int ni = ci + FlowRouterDirs.DX[k], nj = cj + FlowRouterDirs.DZ[k];
                    if (ni < 0 || nj < 0 || ni >= b || nj >= b) continue;
                    int nb = nj * b + ni;
                    if (seen[nb] || !(h[nb] < 0 || (pocket != null && pocket[nb]))) continue;
                    seen[nb] = true;
                    queue[tail++] = nb;
                }
            }
            if (edge || tail > ENCLOSED_CAP) continue;
            for (int q = 0; q < tail; q++) if (h[queue[q]] < 0) h[queue[q]] = 0f;
            // The lowest way out (the highest point on it as low as can be) to the sea.
            round++;
            java.util.PriorityQueue<long[]> pq = new java.util.PriorityQueue<>((x, y) -> Float.compare(Float.intBitsToFloat((int) x[0]), Float.intBitsToFloat((int) y[0])));
            for (int q = 0; q < tail; q++) {
                int c = queue[q];
                stamp[c] = round; best[c] = h[c]; parent[c] = -1;
                pq.add(new long[] {Float.floatToIntBits(h[c]), c});
            }
            int out = -1; float rim = 0;
            while (!pq.isEmpty()) {
                long[] e = pq.poll();
                int c = (int) e[1];
                float p = Float.intBitsToFloat((int) e[0]);
                if (p > best[c]) continue;
                int ci = c % b, cj = c / b;
                if (h[c] < 0 && parent[c] >= 0) { out = c; rim = p; break; }
                if (ci == 0 || cj == 0 || ci == b - 1 || cj == b - 1) { out = c; rim = p; break; }   // or out of the block, towards a sea beyond it
                for (int k = 0; k < 8; k++) {
                    int ni = ci + FlowRouterDirs.DX[k], nj = cj + FlowRouterDirs.DZ[k];
                    if (ni < 0 || nj < 0 || ni >= b || nj >= b) continue;
                    int nb = nj * b + ni;
                    float np = Math.max(p, h[nb]);
                    if (stamp[nb] == round && best[nb] <= np) continue;
                    stamp[nb] = round; best[nb] = np; parent[nb] = c;
                    pq.add(new long[] {Float.floatToIntBits(np), nb});
                }
            }
            if (out < 0 || rim <= 0.5f) continue;
            if (tail < OUTLET_MIN && rim > OUTLET_CUT) continue;         // small hollows in the hills fill to their rim as before
            float lvl = Math.max(0f, rim - OUTLET_CUT);
            for (int c = out; c >= 0; c = parent[c]) if (h[c] > lvl) h[c] = lvl;
        }
    }    // ------------------------------------------------------------------------
    // Wetness: the water rivers and lakes get
    // ------------------------------------------------------------------------

    /*
     * Rain comes from the humidity (wind off the sea, distance inland, rain
     * shadows: ClimateModel). Part of it evaporates again, more where it is
     * warm; what is left runs off into creeks, rivers and lakes. The share
     * left follows the Budyko curve in Fu's form: with dryness
     * phi = evaporation demand / rain,
     *     runoff = rain * ((1 + phi^w)^(1/w) - phi),
     * nearly all of the rain where it is cold and wet (phi small), almost
     * nothing where it is hot and dry (phi 3 and more). w = 2.6 is the usual
     * fit to real catchments.
     *
     * Why (the user, 2026-11-18): the number of creeks and of lakes away from
     * rivers, and their sizes, should follow how wet a place is, not its
     * biome. Before, the erosion's rain (precip, 0.35 + 1.3 x humidity) fed
     * the rivers too, and only deserts (vanilla's hottest temperature band)
     * were special: creeks and lakes living on desert rain alone were left
     * out there. Measured then (WetWater, scratch tool; seeds 2026, 7, 12345,
     * 3 x 3 regions): creek heads only about 2.5 times denser in the wettest
     * tenth of the humidity range than in the driest; lakes in hollows 10 to
     * 25 times MORE common in the driest (the flat interiors); and as much
     * desert on wet coasts as in dry interiors, because the table makes all
     * of its hottest band desert.
     *
     * RUNOFF_SCALE gives land as much water in total as precip did (same
     * seeds). Then the driest tenth of the humidity range gets about a tenth
     * of the water it got, the wettest about 1.6 times; cold land
     * (temperature below -0.6) about 1.5 times, hot land (0.45 and up) about
     * 0.6 times. The rain here is steeper than precip (RAIN_DRY .. RAIN_WET)
     * so that humidity, not warmth, decides most.
     * Rejected: humidity alone, without evaporation: the deserts on wet
     * coasts (about half the desert land on those seeds) would get as many
     * creeks as temperate land, and cold land no more than warm.
     *
     * Hot land (2026-11-19). In game, deserts still had almost as many creeks
     * as anywhere else (WaterByHeat, scratch, seeds 7, 12345, 2026: 1.37
     * creek heads per 1000 land nodes in the hot band against 1.78
     * elsewhere), and the user asked for water features about 8 times rarer
     * in deserts and twice as common everywhere else. So the hottest climates
     * evaporate HOT_EVAPORATION times more on top (ramping in over HOT_FROM ..
     * HOT_TO; vanilla's hottest band, desert and badlands, begins at 0.45
     * here): about a sixteenth of the runoff they had, which with creeks
     * starting at half the catchment (RiverNetwork.CREEK_START) is about an
     * eighth of the creeks. The rest of the doubling is in CREEK_START,
     * LAKE_LATTICE / LAKE_CHANCE and RiverRasterizer.DLAKE_MIN_INFLOW.
     */

    /** Rain from humidity 0..1, for rivers and lakes (the erosion keeps its gentler precip). */
    static final double RAIN_DRY = 0.15, RAIN_WET = 1.85;
    /** Evaporation demand at temperature 0 (temperate), in rain units, and the warming that doubles it. */
    static final double EVAPORATION_TEMPERATE = 0.9, EVAPORATION_DOUBLING = 0.7;
    /** Hot climates: this many times more evaporation on top, ramping in between these temperatures. */
    static final double HOT_EVAPORATION = 9.0, HOT_FROM = 0.40, HOT_TO = 0.45;
    /** Fu's parameter of the Budyko curve. */
    static final double BUDYKO_W = 2.6;
    /** Runoff scale (as much water on land in total as precip gave), and the mean runoff of land nodes then. */
    static final double RUNOFF_SCALE = 2.83, RUNOFF_MEAN = 0.90;

    /**
     * Lake evaporation, less extreme (the user, 2026-11-19: squeeze it into 10 %
     * .. 90 % of its maximum). The physical value (open water's demand beyond
     * the rain, discharge units per node; scratch EvapRange, seeds 7, 12345,
     * 2026) is 0 on 54 % of the land outside deserts, at most 2.4 on 90 % of
     * it, 30-39 on the strip beside the desert band and 40-51 in deserts.
     * Squeezed against the desert maximum (51), the floor (5.1) was more than
     * most land ever had and lakes on streams outside deserts fell by 88 %.
     * So the maximum is that of typical land, EVAP_TYPICAL (the 90th
     * percentile outside deserts). The squeezed range is 20 % .. 50 % of it
     * (the user: first 10 .. 90 %, then 20 .. 80 %, then the top to 60 %,
     * then 50 %).
     * Until then values above EVAP_TYPICAL were all capped at the top, so
     * savannas beside the desert band (30-39), the desert edge and deserts
     * (40-51) all had the same value; the user wanted the middle values
     * spread too. Now the whole physical range 0 .. EVAP_RAW_MAX maps onto
     * EVAP_LOW .. EVAP_HIGH by log(1 + raw): typical land (0 .. 2.4) takes
     * the first third of the range, the hot strip and deserts the rest,
     * each still in order.
     */
    static final double EVAP_TYPICAL = 2.4, EVAP_RAW_MAX = 51.2;
    static final double EVAP_LOW = 0.2 * EVAP_TYPICAL, EVAP_HIGH = 0.5 * EVAP_TYPICAL;

    static double lakeEvaporation(double raw) {
        double t = Math.log1p(Math.min(Math.max(0, raw), EVAP_RAW_MAX)) / Math.log1p(EVAP_RAW_MAX);
        return EVAP_LOW + (EVAP_HIGH - EVAP_LOW) * t;
    }

    static double rain(double humid) {
        return RAIN_DRY + (RAIN_WET - RAIN_DRY) * humid;
    }

    /** Evaporation demand at temperature t (sea-level temperature minus altitude cooling), in rain units. */
    static double evaporationDemand(double t) {
        double hot = 1.0 + HOT_EVAPORATION * smoothstep(HOT_FROM, HOT_TO, t);
        return EVAPORATION_TEMPERATE * StrictMath.pow(2.0, t / EVAPORATION_DOUBLING) * hot;
    }

    /** Water that runs off a node, in discharge units (about 1 for an average node). */
    static double runoff(double rain, double demand) {
        double phi = demand / rain;
        return RUNOFF_SCALE * rain * (StrictMath.pow(1.0 + StrictMath.pow(phi, BUDYKO_W), 1.0 / BUDYKO_W) - phi);
    }

    /**
     * Erosion leaves no pits, so there would be no lakes. Bowls are dug into
     * gently sloping valley floors; the final flow routing fills each bowl to
     * its lowest rim point and the water carries on from there: as a river
     * (a lake on a river) or, from a stream smaller than a creek, unseen (a
     * lake away from rivers).
     *
     * How many: one candidate spot per LAKE_LATTICE x LAKE_LATTICE nodes,
     * chosen by hash, and a lake there with chance LAKE_CHANCE times
     * wetness^1.5, where wetness is that of the water arriving (the runoff of
     * the spot's catchment per node over the land's mean), at most
     * LAKE_WET_MAX times. An average place gets twice as many lakes as
     * before wetness counted (0.7 per 28 x 28 nodes, one candidate each; the
     * user, 2026-11-19: "twice as common" outside deserts), wetness 2 about
     * 2.8 times that, the wettest land (about 2.9) 4 times, half the average
     * a third, places where hardly anything runs off none. (With the plain
     * wetness, wet land got only about twice as many lakes as before: there,
     * lakes in hollows are rare, because the wettest land is coasts and
     * windward slopes, where hollows are shallow.) Not dug where the full lake
     * would lose more to evaporation than flows in (RiverNetwork keeps such
     * hollows dry too). How large: the more water flows in, the larger and
     * deeper, plus a little chance.
     */
    static final int LAKE_LATTICE = 10;
    // LAKE_WET_MAX was 4 until 2026-11-20 (the user: "decrease lake count in very
    // humid areas but not their size"): the chance grows with wetness only up to
    // 2 x the average now; a lake's size comes from its inflow, unchanged.
    static final double LAKE_CHANCE = 0.22, LAKE_WET_MAX = 2.0;
    /** A lake bowl is up to this many times longer than wide (digLakeBasins). */
    static final double LAKE_STRETCH = 2.6;
    /** A lake bowl keeps this many nodes from the region's edge (past the halo ring). */
    static final int LAKE_EDGE = 4;

    /**
     * @param f           flow with discharge (runoff-weighted)
     * @param area        catchment per node, unweighted (nodes)
     * @param evaporation per node, see generate
     */
    private static void digLakeBasins(long seed, WorldSettings s, int rx, int rz, int n, float[] h, FlowField f,
                                      float[] area, float[] evaporation) {
        double ys = s.yScale;
        for (int bj = 0; bj * LAKE_LATTICE < n; bj++) {
            for (int bi = 0; bi * LAKE_LATTICE < n; bi++) {
                long hs = Hash.of(Hash.of(seed, rx, rz, 99L), bi, bj);
                double draw = Hash.unit(hs);
                if (draw >= LAKE_CHANCE * LAKE_WET_MAX * s.lakeFrequency) continue;     // no lake at any wetness
                // Try a few spots in this lattice cell; the first suitable one decides.
                for (int attempt = 0; attempt < 12; attempt++) {
                    long ha = Hash.of(hs, attempt);
                    int ci = bi * LAKE_LATTICE + (int) (Hash.unit(ha) * LAKE_LATTICE);
                    int cj = bj * LAKE_LATTICE + (int) (Hash.unit(Hash.mix(ha)) * LAKE_LATTICE);
                    if (ci < 12 || cj < 12 || ci >= n - 12 || cj >= n - 12) continue;
                    int c = cj * n + ci, r = f.receiver[c];
                    if (f.isOcean(c) || r < 0 || f.isOcean(r)) continue;
                    double base = h[c] / ys, flowIn = f.discharge[c];
                    if (base < 4 || base > 150 || flowIn < 12) continue;
                    if (h[c] - h[r] > 1.2 * ys) continue;                 // too steep: the bowl would not hold water
                    // 0 for the smallest streams that get a lake, 1 at 40 times that discharge.
                    double inflow = Math.max(0, Math.min(1, Math.log(flowIn / 12.0) / Math.log(40.0)));
                    double radius = 3.5 + 6.5 * (0.65 * inflow + 0.35 * Hash.unit(Hash.of(ha, 1)));
                    double wet = flowIn / (area[c] * RUNOFF_MEAN);
                    if (draw >= LAKE_CHANCE * s.lakeFrequency * Math.min(LAKE_WET_MAX, wet <= 1 ? wet : wet * Math.sqrt(wet))) break;
                    // The lake fills about half the bowl's disc; would it lose more than flows in?
                    if (flowIn < 0.5 * Math.PI * radius * radius * evaporation[c]) break;
                    double depth = (6.0 + 8.0 * (0.65 * inflow + 0.35 * Hash.unit(Hash.of(ha, 2)))) * Math.sqrt(ys);
                    // The bowl's outline is not a circle (the user: lakes on flat
                    // plateaus came out "very circular"; on flat ground a lake fills
                    // its bowl to the rim, so it takes the bowl's outline): stretched
                    // 1 .. LAKE_STRETCH along a random direction, lobed by two waves of
                    // its own, its floor roughened. Same area as the round bowl.
                    long hb = Hash.of(ha, 3);
                    double stretch = 1.0 + (LAKE_STRETCH - 1.0) * Hash.unit(hb), ang = Math.PI * Hash.unit(Hash.mix(hb));
                    double ca = Math.cos(ang), sa = Math.sin(ang), ra = radius * Math.sqrt(stretch), rb = radius / Math.sqrt(stretch);
                    double p2 = 6.283 * Hash.unit(Hash.mix(hb + 1)), p3 = 6.283 * Hash.unit(Hash.mix(hb + 2));
                    double a2 = 0.12 + 0.14 * Hash.unit(Hash.mix(hb + 3)), a3 = 0.06 + 0.1 * Hash.unit(Hash.mix(hb + 4));
                    int rad = (int) Math.ceil(ra * (1 + a2 + a3)) + 1;
                    // The whole bowl inside the region (the user, 2026-12-04: "river
                    // basins which are the same basin but get split by region
                    // borders"): a bowl only digs its own region's ground, and the
                    // neighbour's side of the border stayed undug, the lake cut off
                    // in a straight line there. Too near the edge: another spot.
                    if (ci - rad < LAKE_EDGE || cj - rad < LAKE_EDGE || ci + rad >= n - LAKE_EDGE || cj + rad >= n - LAKE_EDGE) continue;
                    for (int dj = -rad; dj <= rad; dj++) {
                        for (int di = -rad; di <= rad; di++) {
                            int qi = ci + di, qj = cj + dj;
                            if (qi < 0 || qj < 0 || qi >= n || qj >= n) continue;
                            double u = (di * ca + dj * sa) / ra, v = (-di * sa + dj * ca) / rb, th = Math.atan2(v, u);
                            double lobe = 1.0 + a2 * Math.cos(2 * th + p2) + a3 * Math.cos(3 * th + p3);
                            double d2 = (u * u + v * v) / (lobe * lobe);
                            if (d2 >= 1) continue;
                            int q = qj * n + qi;
                            if (h[q] < 0) continue;                        // never touch the sea
                            double rough = 0.85 + 0.3 * Hash.unit(Hash.of(hb, qi, qj));
                            double w = (1 - d2) * (1 - d2) * rough;
                            h[q] = (float) Math.max(0.5, h[q] - depth * w);
                        }
                    }
                    break;
                }
            }
        }
    }
    /** The 8 neighbour offsets (same order as the flow router). */
    private static final class FlowRouterDirs {
        static final int[] DX = {1, 1, 0, -1, -1, -1, 0, 1};
        static final int[] DZ = {0, 1, 1, 1, 0, -1, -1, -1};
    }
}
