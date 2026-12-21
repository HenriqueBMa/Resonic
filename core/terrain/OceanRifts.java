package core.terrain;

import static core.util.Noise.smoothstep;

import core.rivers.ColumnPatch;
import core.util.Noise;

/**
 * The rift down the middle of a mid-ocean ridge (plate worlds): where two
 * plates pull apart far out at sea, a narrow ravine along the boundary,
 * its floor about FLOOR_Y (the user, 2026-12-03: "make a ravine that goes as
 * deep as y -30, with tons of magma blocks down there"). Block by block from
 * the plates (Plates.sample per column, global), so it runs on unbroken
 * across chunks and regions.
 *
 * Only open sea: continentalness below SEA_CONT (full 0.2 below it),
 * fading in as the plates part faster (none below MIN_OPEN of Plates'
 * divergence). Half-width HALF_MIN .. HALF_MAX blocks, wider the faster
 * they part, walls ragged and steep. The floor gets magma (ROCK_MAGMA, the
 * mod lays it under the water too), the walls basalt; a cave lid keeps the
 * rock under it whole. Mid-ocean ridges on Earth do have an axial valley
 * (a few km wide, up to 1-2 km deep on slow ridges); this one is deepened
 * for the game.
 */
final class OceanRifts {
    private OceanRifts() {}

    static final int FLOOR_Y = -30;
    // Until 2026-12-03 (second round) also only between two oceanic plates and from
    // divergence 0.15: about a fifth of the boundaries splitting at sea got a rift (the
    // user: "im not seeing the ocean drop to y -30 where the plates split apart");
    // over half of them had a sunken continental plate on one side. Now any open sea.
    static final double HALF_MIN = 5, HALF_MAX = 13, MIN_OPEN = 0.06, FULL_OPEN = 0.35, SEA_CONT = -0.3;

    /**
     * How far block column (x, z) (global node gx, gz) is pulled down to the rift
     * floor, 0 .. 1 (1 on the floor); q is filled. Shared by carve and the map.
     */
    static double depth(long seed, PlateWorld pw, Plates.Sample q, double cell, double gx, double gz, double x, double z) {
        pw.plates.sample(gx, gz, q);
        if (q.conv >= -MIN_OPEN) return 0;
        double open = smoothstep(MIN_OPEN, FULL_OPEN, -q.conv);
        double sea = 1 - smoothstep(SEA_CONT - 0.2, SEA_CONT, q.cont);
        double f = open * sea;
        if (f <= 0) return 0;
        double half = (HALF_MIN + (HALF_MAX - HALF_MIN) * open) * (0.8 + 0.3 * Noise.fbm(seed + 611, gx / 6.0, gz / 6.0, 2));
        double d = q.boundary * cell + 1.5 * Noise.fbm(seed + 612, x / 7.0, z / 7.0, 2);   // blocks from the axis, ragged
        if (d >= half) return 0;
        return (1 - smoothstep(0.55, 1.0, d / half)) * f;                     // 1 on the floor, steep walls
    }

    /** The ground at block (x, z) whose ground before the rift is g (blocks, y), for the map. */
    static double mapGround(WorldModel m, double x, double z, double g, Plates.Sample q) {
        WorldSettings s = m.settings;
        double cell = s.cellSize();
        double gx = (x - Region.originOfX(0, s)) / cell, gz = (z - Region.originOfZ(0, s)) / cell;
        double tf = depth(m.seed, PlateWorld.of(m.seed, s), q, cell, gx, gz, x, z);
        if (tf <= 0) return g;
        double floor = FLOOR_Y + 3 * Noise.fbm(m.seed + 613, x / 9.0, z / 9.0, 2);
        return g + (Math.min(g, floor) - g) * tf;
    }

    /** Lowers patch p's sea columns into the rift where there is one. */
    static void carve(WorldModel m, ColumnPatch p) {
        WorldSettings s = m.settings;
        PlateWorld pw = PlateWorld.of(m.seed, s);
        double cell = s.cellSize(), ox = Region.originOfX(0, s), oz = Region.originOfZ(0, s);
        // Cheap test at the chunk's middle: no rift within reach, nothing to do.
        Plates.Sample c = pw.plates.sample((p.x0 + p.w * 0.5 - ox) / cell, (p.z0 + p.h * 0.5 - oz) / cell, null);
        double reach = (HALF_MAX + 2) / cell + 0.75 * Math.max(p.w, p.h) / cell;
        if (c.conv > -MIN_OPEN * 0.8 || c.boundary > reach * 1.5 || c.cont > SEA_CONT + 0.3) return;
        boolean any = false;
        for (int k = 0; k < p.w * p.h; k++) any |= (p.flags[k] & ColumnPatch.OCEAN) != 0;
        if (!any) return;
        Plates.Sample q = new Plates.Sample();
        for (int k = 0; k < p.w * p.h; k++) {
            if ((p.flags[k] & ColumnPatch.OCEAN) == 0 || !p.hasWater(k)) continue;
            int x = p.x0 + k % p.w, z = p.z0 + k / p.w;
            double gx = (x + 0.5 - ox) / cell, gz = (z + 0.5 - oz) / cell;
            int g = p.groundY[k];
            double tf = depth(m.seed, pw, q, cell, gx, gz, x, z);
            if (tf <= 0) continue;
            double floor = FLOOR_Y + 3 * Noise.fbm(m.seed + 613, x / 9.0, z / 9.0, 2);
            int ng = (int) Math.floor(g + (Math.min(g, floor) - g) * tf);
            if (ng >= g) continue;
            p.groundY[k] = (short) ng;
            p.rock[k] = tf > 0.85 ? ColumnPatch.ROCK_MAGMA : ColumnPatch.ROCK_BASALT;
            p.sealBottomY[k] = (short) Math.min(p.sealBottomY[k], ng + 1);
            p.capY[k] = (short) Math.min(p.capY[k], ng - 6);
            p.overhang[k] = 0;
        }
    }
}
