package core.rivers;

/**
 * Enforces the block-level water invariants. This is the safety net that turns
 * "the carving formulas usually produce sound channels" into "water cannot
 * escape", independent of how good those formulas are.
 *
 * Works on integer grids, all levels relative to the sea surface block
 * (level 0 = y of the top sea water block):
 *   ground[c] = level of the highest solid block;
 *   pool[c]   = level of the highest STILL (source) water block;
 *   top[c]    = level of the water surface block, >= pool[c].
 * Dry cells have pool = top = NONE. In a wet cell, ground <= pool - 1 and
 *   top == pool                still water;
 *   top == pool + 1            a flowing block lying on the pool (surface ramp
 *                              below a 1-block step, see RiverNetwork.Edge);
 *   top >  pool + 1            flowing block on falling water on the pool
 *                              (foot of a taller step: a small waterfall).
 * Flowing or falling water that stands on water or air never spreads sideways
 * in Minecraft, so only the still water needs banks.
 *
 * INVARIANTS after the pass
 *   I1  wet cell:  ground <= pool - 1 <= top - 1   (still water stands on a bed)
 *   I2  dry cell:  ground >= pool of every wet 4-neighbour  (banks hold the water)
 *   I3  wet cell:  at most ONE 4-neighbour has still water above this cell's
 *                  still water (pool_n > pool_c, and n really has still water)
 *
 * WHY I3. An air or flowing block that touches TWO still-water source blocks,
 * and stands on a solid block or a source, becomes a source itself
 * (Minecraft's infinite-water rule); the next block then has two source
 * neighbours too, and so on: the higher level creeps downstream over the
 * whole lower reach and over its banks. Cells violating I3 are turned into
 * rocks (dry, as high as their former water surface).
 *
 * LOCALITY. A cell's result depends only on input cells within Chebyshev
 * distance 2. The rasterizer therefore computes a 2-cell margin and the result
 * is identical no matter how the world is cut into chunks.
 */
public final class SealPass {
    private SealPass() {}

    public static final int NONE = Integer.MIN_VALUE;
    /** How far below a bed or bank the solid seal extends. */
    public static final int SEAL_THICKNESS = 3;

    /**
     * @param W,H         grid size including the 2-cell margin
     * @param ground      in/out
     * @param pool        in/out (NONE for dry)
     * @param top         in/out (NONE for dry)
     * @param flags       in/out, ColumnPatch flag bits
     * @param sealBottom  out: lowest level that must stay solid; ground+1 if the cell is not sealed
     * Results are valid for cells at least 2 away from the grid border.
     */
    public static void apply(int W, int H, int[] ground, int[] pool, int[] top, int[] flags, int[] sealBottom) {
        int n = W * H;

        // I1 on the raw input (the rasterizer already guarantees it; this is a guard).
        for (int c = 0; c < n; c++) {
            if (top[c] == NONE) continue;
            if (pool[c] > top[c]) pool[c] = top[c];
            if (ground[c] > pool[c] - 1) ground[c] = pool[c] - 1;
        }

        // I3: decide rocks from the inputs only, so the decision for a cell
        // does not depend on the order cells are visited in.
        boolean[] rock = new boolean[n];
        for (int z = 1; z < H - 1; z++) {
            for (int x = 1; x < W - 1; x++) {
                int c = z * W + x;
                if (top[c] == NONE) continue;
                int higher = 0;
                for (int k = 0; k < 4; k++) {
                    int nb = c + (k == 0 ? -1 : k == 1 ? 1 : k == 2 ? -W : W);
                    if (higherSource(nb, c, ground, pool, top)) higher++;
                }
                if (higher >= 2) rock[c] = true;
            }
        }
        for (int c = 0; c < n; c++) {
            if (!rock[c]) continue;
            ground[c] = Math.max(ground[c], top[c]); // rock top at least at the old water surface
            pool[c] = NONE;
            top[c] = NONE;
            flags[c] = (flags[c] & ~(ColumnPatch.RIVER | ColumnPatch.LAKE | ColumnPatch.OCEAN | ColumnPatch.POND)) | ColumnPatch.ROCK;
        }

        // I2 and seal ranges. Raising a dry cell cannot break any invariant,
        // so one sweep is enough. Writes go to ground[] of DRY cells only and
        // reads use ground[] of WET cells only, so the sweep order is irrelevant.
        for (int z = 2; z < H - 2; z++) {
            for (int x = 2; x < W - 2; x++) {
                int c = z * W + x;
                if (top[c] != NONE) {
                    flags[c] |= ColumnPatch.SEALED;
                    sealBottom[c] = ground[c] - SEAL_THICKNESS;
                    continue;
                }
                int maxPool = NONE, minBed = Integer.MAX_VALUE;
                for (int k = 0; k < 4; k++) {
                    int nb = c + (k == 0 ? -1 : k == 1 ? 1 : k == 2 ? -W : W);
                    if (top[nb] == NONE) continue;
                    if (pool[nb] > maxPool) maxPool = pool[nb];
                    if (ground[nb] < minBed) minBed = ground[nb];
                }
                if (maxPool == NONE) {
                    sealBottom[c] = ground[c] + 1;
                } else {
                    if (ground[c] < maxPool) ground[c] = maxPool;
                    flags[c] |= ColumnPatch.SEALED;
                    sealBottom[c] = Math.min(ground[c], minBed - SEAL_THICKNESS);
                }
            }
        }
    }

    /**
     * True if cell nb holds a source block at the level just above cell c's
     * still water (pool_c + 1): that block's level is where Minecraft would
     * turn c's top into a source, as the block under it is c's own source.
     * Until 2026-11-20 any higher still water counted (pool_n > pool_c); but a
     * neighbour whose bed lies at or above pool_c + 1 has no source at that
     * level (the river above a step of 2+ blocks), and over c's top block is
     * only falling water or air, so nothing can form. The free step lines of
     * such steps (RiverNetwork.Edge.free) rely on this.
     */
    private static boolean higherSource(int nb, int c, int[] ground, int[] pool, int[] top) {
        return top[nb] != NONE && pool[nb] >= pool[c] + 1 && ground[nb] < pool[c] + 1;
    }

    /**
     * Counts problems in a finished grid (cells at distance >= 1 from the
     * border are checked). Returns {I1, I2, I3, I4, ramp columns, waterfall feet}:
     *   I4 = flowing surface blocks whose level is not what Minecraft would
     *        compute from their neighbours (1 + lowest neighbouring level at the
     *        same height, a source counting as 0). Such a block stays as placed
     *        until something next to it changes, then takes the computed level.
     * The last two are counts of cells, for information.
     */
    public static int[] verify(int W, int H, int[] ground, int[] pool, int[] top, int[] flow) {
        int v1 = 0, v2 = 0, v3 = 0, v4 = 0, ramps = 0, curtains = 0;
        for (int z = 1; z < H - 1; z++) {
            for (int x = 1; x < W - 1; x++) {
                int c = z * W + x;
                int[] nbs = {c - 1, c + 1, c - W, c + W};
                if (top[c] != NONE) {
                    if (pool[c] > top[c] || ground[c] > pool[c] - 1) v1++;
                    int higher = 0;
                    for (int nb : nbs) if (higherSource(nb, c, ground, pool, top)) higher++;
                    if (higher >= 2) v3++;
                    if (top[c] > pool[c]) {
                        if (top[c] == pool[c] + 1) ramps++; else curtains++;
                        // Minecraft recomputes a flowing block as 1 + the lowest level
                        // among its neighbours at the same height (a source counts as 0).
                        int want = Integer.MAX_VALUE;
                        for (int nb : nbs) {
                            if (top[nb] == NONE) continue;
                            int y = top[c];
                            if (ground[nb] < y && y <= pool[nb]) want = Math.min(want, 1);              // source there
                            else if (top[nb] == y && top[nb] > pool[nb]) want = Math.min(want, flow[nb] + 1);
                        }
                        if (want != flow[c]) v4++;
                    }
                } else {
                    for (int nb : nbs) if (top[nb] != NONE && ground[c] < pool[nb]) { v2++; break; }
                }
            }
        }
        return new int[] {v1, v2, v3, v4, ramps, curtains};
    }

    /** {@link #verify} on a ColumnPatch. */
    public static int[] verify(ColumnPatch p, int seaTopY) {
        int n = p.w * p.h;
        int[] ground = new int[n], pool = new int[n], top = new int[n], flow = new int[n];
        for (int i = 0; i < n; i++) {
            ground[i] = p.groundY[i] - seaTopY;
            top[i] = p.hasWater(i) ? p.waterY[i] - seaTopY : NONE;
            pool[i] = p.hasWater(i) ? p.poolY[i] - seaTopY : NONE;
            flow[i] = p.flow[i];
        }
        return verify(p.w, p.h, ground, pool, top, flow);
    }
}
