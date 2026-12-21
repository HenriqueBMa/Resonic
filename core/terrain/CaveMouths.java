package core.terrain;

import core.rivers.ColumnPatch;
import core.util.Hash;

/**
 * Cave mouths (new worlds, WorldSettings.smallCaveMouths). The user,
 * 2026-11-27: "caves ruin terrain too much ... reduce their entrance size to
 * at most like 40 meters squared ... the cave exists in the same way, but
 * doesnt break as much of the terrain when it reaches the surface".
 *
 * Caves (vanilla's noise caves and carvers) are generated exactly as before,
 * but the top LID blocks of every land column are kept solid (ColumnPatch.capY,
 * enforced by the mod's Shield like the river and coast shields). The lid has
 * holes: one mouth per MOUTH_CELL x MOUTH_CELL square of the world, at a
 * place picked by the seed. In a mouth's core (radius MOUTH_R = 3.5 blocks,
 * about 38 m2) there is no lid, so a cave passing under it opens to the
 * surface there; around the core the lid thickens over FUNNEL blocks to its
 * full depth, so the opening is a funnel that widens downwards into the
 * cave rather than a shaft. Most mouths have no cave under them and leave
 * no trace; where a cave comes up elsewhere it stays roofed.
 *
 * Measured from the LOWEST ground in the column and its neighbours (within
 * the chunk), not the column's own: on a steep slope a cave would otherwise
 * open the hillside from the side, below the lid of the uphill columns.
 * Near chunk edges only the neighbours inside the chunk count (ColumnPatch
 * is one chunk), so a slope there may get a slightly thinner lid.
 *
 * Water columns get no lid: their beds have the seal already, and the sea
 * floor is left as it was.
 *
 * Rejected:
 *  - thinning caves near the surface in the density functions: changes the
 *    caves themselves (the user wants them as they are), and vanilla's
 *    cave noises are interpolated, so their openings cannot be sized;
 *  - one mouth only where a cave actually reaches the surface: needs the
 *    caves of neighbouring chunks, which breaks chunk order independence.
 * Uncertain: whether LID = 8 is enough over vanilla's largest cheese caves;
 * the lid is solid either way, but a thin roof over a huge cave may look odd.
 */
public final class CaveMouths {
    private CaveMouths() {}

    /** Blocks of solid lid under the ground, away from mouths. */
    static final int LID = 8;
    /** One mouth per square of this side (blocks). */
    static final int MOUTH_CELL = 32;
    /** Radius of a mouth's open core (blocks): pi * 3.5^2 = 38 m2. */
    static final double MOUTH_R = 3.5;
    /** Over this many blocks outside the core the lid grows to its full depth. */
    static final double FUNNEL = 4.0;

    /** Sets capY for the land columns of patch p. */
    static void lid(long seed, ColumnPatch p) {
        for (int j = 0; j < p.h; j++) {
            for (int i = 0; i < p.w; i++) {
                int k = j * p.w + i;
                if (p.hasWater(k)) continue;
                int x = p.x0 + i, z = p.z0 + j;
                double d = mouthDistance(seed, x, z);
                if (d <= MOUTH_R) continue;                          // the open core of a mouth
                int lid = (int) Math.ceil(LID * Math.min(1.0, (d - MOUTH_R) / FUNNEL));
                int low = p.groundY[k];
                for (int dj = -1; dj <= 1; dj++) {
                    for (int di = -1; di <= 1; di++) {
                        int qi = i + di, qj = j + dj;
                        if (qi < 0 || qj < 0 || qi >= p.w || qj >= p.h) continue;
                        low = Math.min(low, p.groundY[qj * p.w + qi]);
                    }
                }
                p.capY[k] = (short) Math.min(p.capY[k], low - lid + 1);
            }
        }
    }

    /** Distance (blocks) from the centre of block (x, z) to the nearest mouth. */
    static double mouthDistance(long seed, int x, int z) {
        int cx = Math.floorDiv(x, MOUTH_CELL), cz = Math.floorDiv(z, MOUTH_CELL);
        double best = Double.MAX_VALUE, px = x + 0.5, pz = z + 0.5;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                long h = Hash.of(seed ^ 0x4D4F555448L, cx + dx, cz + dz);
                // Centre anywhere in the square but MOUTH_R + FUNNEL from its edges,
                // so the 3 x 3 squares around always hold the nearest one.
                double m = MOUTH_R + FUNNEL, span = MOUTH_CELL - 2 * m;
                double mx = (cx + dx) * (double) MOUTH_CELL + m + span * Hash.unit(h);
                double mz = (cz + dz) * (double) MOUTH_CELL + m + span * Hash.unit(Hash.of(h, 1));
                best = Math.min(best, Math.hypot(px - mx, pz - mz));
            }
        }
        return best;
    }
}
