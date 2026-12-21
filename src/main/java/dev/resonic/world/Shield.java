package dev.resonic.world;

import core.rivers.ColumnPatch;

/**
 * The single definition of "blocks that caves and carvers may not remove".
 *
 *  1. The seal: beds and banks of every water column (ColumnPatch.SEALED),
 *     a few blocks thick. Without it water would drain into caves.
 *  2. A wider, tapering zone under the ground next to rivers and lakes:
 *     12 blocks thick at the water, 3 blocks thick 20 blocks away. Without
 *     it a cave mouth beside a river leaves the river hanging in the air as
 *     a thin ribbon of bank blocks.
 *  3. The coast guard (ColumnPatch.coastGuardY, core.terrain.Coast.guard):
 *     land within about 24 blocks of the sea, from its surface down to 10
 *     blocks under it and 6 under sea level, so caves never open a beach,
 *     a stony shore or a cliff face (the user: "dont let caves breach the
 *     surface of beaches of any kind").
 *  4. The cave lid (ColumnPatch.capY, core.terrain.CaveMouths): new worlds
 *     only; the top blocks of all land, except at small scattered mouths.
 *  5. The walls beside deep water (ColumnPatch.wallY, core.terrain.WorldModel.walls):
 *     down to the bed of water a block or two away lying deeper than zone 2
 *     reaches, so caves never open the face beside a waterfall or the wall of
 *     a deep lake (the user: "dont let caves breach waterfalls"). Callers ask
 *     WorldModel.walls for the patch first (prepare).
 *
 * Used by ShieldDensity (noise caves) and SurfaceWaterAquifer (carvers).
 * Never protects anything above groundY: that would put stone in the air.
 */
public final class Shield {
    private Shield() {}

    /** Zone 2 reaches this far from the water, in blocks. Keep below 32 (waterDist is exact only that far). */
    public static final int RADIUS = 20;

    /** Works out the patch's walls (zone 5) if not yet done; call before protects. */
    public static ColumnPatch prepare(core.terrain.WorldModel model, ColumnPatch p) {
        if (p.wallY == null) model.walls(p);
        return p;
    }

    /** True if block y of column i must stay solid. */
    public static boolean protects(ColumnPatch p, int i, int y) {
        int ground = p.groundY[i];
        if (y > ground) return false;
        if (y >= p.coastGuardY[i] && !(y >= p.grottoLoY[i] && y <= p.grottoHiY[i])) return true;   // all but a grotto's hollow
        if ((p.flags[i] & ColumnPatch.SEALED) != 0 && y >= p.sealBottomY[i]) return true;
        if (y >= p.capY[i] && !(y >= p.grottoLoY[i] && y <= p.grottoHiY[i])) return true;   // 4. the cave lid (CaveMouths)
        short[] wall = p.wallY;                                 // 5. walls beside deep water (WorldModel.walls)
        if (wall != null && y >= wall[i] && !(y >= p.grottoLoY[i] && y <= p.grottoHiY[i])) return true;
        int d = p.waterDist[i];
        if (d >= RADIUS) return false;
        int thickness = 3 + (9 * (RADIUS - d)) / RADIUS;
        return y >= ground - thickness;
    }

    /**
     * True if no spring (vanilla's spring_water and spring_lava: a single
     * fluid source set into a rock wall with one open side) may be placed at
     * (x, y, z): in the coast guard of its column, or in a column that has a
     * grotto or touches one. Springs there poured down coastal cliff faces
     * and the walls and roofs of the grottoes behind waterfalls (the user:
     * water must "only fall through the water fall"; seed 0 at -3283 78 751,
     * a source in a grotto's roof).
     */
    public static boolean springBlocked(core.terrain.WorldModel model, int x, int y, int z) {
        ColumnPatch p = model.chunk(x >> 4, z >> 4);
        int i = ((z & 15) << 4) | (x & 15);
        if (y >= p.coastGuardY[i] && y <= p.groundY[i] + 1) return true;
        for (int k = 0; k < 5; k++) {
            int nx = x + (k == 1 ? 1 : k == 2 ? -1 : 0), nz = z + (k == 3 ? 1 : k == 4 ? -1 : 0);
            ColumnPatch q = k == 0 ? p : model.chunk(nx >> 4, nz >> 4);
            if (q.hasGrotto(((nz & 15) << 4) | (nx & 15))) return true;
        }
        return false;
    }
}
