package core.terrain;

import core.rivers.ColumnPatch;

/**
 * The hollow a waterfall wears into the ground where it lands (the user,
 * 2026-12-10: the grottoes behind falls "usually look ugly, so lets go with
 * the tnt method"). Like an explosion: RAYS projectiles leave the spot where
 * the water lands (RiverRasterizer.falls) in every direction. Each starts
 * with a speed that grows with the fall's height and the river's width, and
 * loses speed with every block it travels (AIR_COST through air or water),
 * more through soil (DIRT_COST) and most through rock (STONE_COST). While it
 * still has speed, every solid block it passes is removed: water at or
 * below the level of the water the fall lands in, air above it. Unlike TNT
 * it also works under water, so the pool under the fall gets deeper too.
 * No projectile goes further than REACH blocks.
 *
 * The ground is read from the columns (WorldModel.chunk), not the blocks,
 * so every chunk traces the same rays and the hollow joins up across chunk
 * borders: solid at and below a column's groundY, soil in its top SOIL
 * blocks, rock below. Never removed (the projectile stops there): the bed
 * under water standing higher than the fall's own water (BED_ROOF blocks),
 * and a block beside such water (it would pour in).
 */
public final class FallBlast {
    private FallBlast() {}

    /** Receives each removed block: world x, y, z, and whether it becomes water (else air). */
    public interface Sink {
        void cut(int x, int y, int z, boolean water);
    }

    /** Furthest a projectile goes (blocks). */
    public static final int REACH = 24;
    /** Projectiles per fall, spread evenly over the sphere. */
    static final int RAYS = 3000;
    /** Starting speed: per block of fall height, per block of river width; at most V_MAX. */
    static final double V_PER_DROP = 0.9, V_PER_WIDTH = 1.5, V_MAX = 48;
    /** Speed lost per block travelled through air or water, soil, rock. */
    static final double AIR_COST = 1.3, DIRT_COST = 3.5, STONE_COST = 7.0;   // 1, 3, 6 until the user, 2026-12-10: "make them lose speed a bit faster"
    /** Top blocks of a column that count as soil. */
    static final int SOIL = 3;
    /** Blocks under water standing above the fall's own water that always stay. */
    static final int BED_ROOF = 3;
    static final double STEP = 0.4;

    private static final double[][] DIRS = new double[RAYS][3];
    static {
        double ga = Math.PI * (3 - Math.sqrt(5));
        for (int i = 0; i < RAYS; i++) {
            double y = 1 - 2 * (i + 0.5) / RAYS, r = Math.sqrt(1 - y * y), a = ga * i;
            DIRS[i][0] = r * Math.cos(a);
            DIRS[i][1] = y;
            DIRS[i][2] = r * Math.sin(a);
        }
    }

    /** Starting speed of a fall's projectiles. */
    static double speed(double drop, double width) {
        return Math.min(V_MAX, V_PER_DROP * drop + V_PER_WIDTH * width);
    }

    /** Every block of chunk (cx, cz) that the falls near it remove, once or more each. */
    public static void carve(WorldModel model, int cx, int cz, Sink sink) {
        // Cached per chunk: the mod asks again in every pass that must leave
        // the hollow open (the seal repair runs up to 9 times per chunk).
        int slot = (int) (core.util.Hash.of(0x424C5354L, cx, cz) & (CACHE_SLOTS - 1));
        Entry e = CACHE.get(slot);
        if (e == null || e.model != model || e.cx != cx || e.cz != cz) {
            java.util.ArrayList<int[]> list = new java.util.ArrayList<>();
            int x0 = cx << 4, z0 = cz << 4;
            for (double[] f : model.fallsNear(x0 - REACH - 2, z0 - REACH - 2, x0 + 16 + REACH + 2, z0 + 16 + REACH + 2))
                for (int[] c : blast(model, f)) if ((c[0] >> 4) == cx && (c[2] >> 4) == cz) list.add(c);
            e = new Entry(model, cx, cz, list.toArray(new int[0][]));
            CACHE.set(slot, e);
        }
        for (int[] c : e.cells) if (c[3] != 2) sink.cut(c[0], c[1], c[2], c[3] != 0);
    }

    /** Receives each air block the smoothing pass fills (smooth): world x, y, z. */
    public interface Filler {
        void fill(int x, int y, int z);
    }

    /** Every air block of chunk (cx, cz) that the falls near it fill (with a copy of a neighbour). */
    public static void fills(WorldModel model, int cx, int cz, Filler filler) {
        carve(model, cx, cz, (x, y, z, w) -> {});                         // makes sure the chunk's entry is cached
        int slot = (int) (core.util.Hash.of(0x424C5354L, cx, cz) & (CACHE_SLOTS - 1));
        Entry e = CACHE.get(slot);
        if (e == null || e.model != model || e.cx != cx || e.cz != cz) {
            // (pushed out by another thread: work it out again, without the cache)
            int x0 = cx << 4, z0 = cz << 4;
            for (double[] f : model.fallsNear(x0 - REACH - 2, z0 - REACH - 2, x0 + 16 + REACH + 2, z0 + 16 + REACH + 2))
                for (int[] c : blast(model, f)) if (c[3] == 2 && (c[0] >> 4) == cx && (c[2] >> 4) == cz) filler.fill(c[0], c[1], c[2]);
            return;
        }
        for (int[] c : e.cells) if (c[3] == 2) filler.fill(c[0], c[1], c[2]);
    }

    private record Entry(WorldModel model, int cx, int cz, int[][] cells) {}
    private static final int CACHE_SLOTS = 1024;
    private static final java.util.concurrent.atomic.AtomicReferenceArray<Entry> CACHE = new java.util.concurrent.atomic.AtomicReferenceArray<>(CACHE_SLOTS);

    private record FallEntry(WorldModel model, double x, double z, int[][] cells) {}
    private static final java.util.concurrent.atomic.AtomicReferenceArray<FallEntry> FALLS = new java.util.concurrent.atomic.AtomicReferenceArray<>(256);

    /**
     * Every block one fall removes ({x, y, z, 1 if it becomes water}), worked
     * out for the whole fall at once (cached), so the chunks round it agree.
     */
    static int[][] blast(WorldModel model, double[] f) {
        int slot = (int) (core.util.Hash.of(0x46414C4CL, Double.doubleToLongBits(f[0]), Double.doubleToLongBits(f[1])) & 255);
        FallEntry fe = FALLS.get(slot);
        if (fe != null && fe.model == model && fe.x == f[0] && fe.z == f[1]) return fe.cells;
        int[][] cells = trace(model, f);
        FALLS.set(slot, new FallEntry(model, f[0], f[1], cells));
        return cells;
    }

    private static int[][] trace(WorldModel model, double[] f) {
        double ox = f[0], oz = f[1];
        int fy = (int) f[4];
        double oy = fy + 0.5;
        double v0 = speed(f[5], f[6]);
        double reach = Math.min(REACH, v0 / AIR_COST);
        Columns cols = new Columns(model);
        java.util.HashSet<Long> hit = new java.util.HashSet<>();
        for (double[] d : DIRS) {
            double v = v0;
            for (double s = STEP; s <= reach && v > 0; s += STEP) {
                double px = ox + d[0] * s, py = oy + d[1] * s, pz = oz + d[2] * s;
                int bx = (int) Math.floor(px), by = (int) Math.floor(py), bz = (int) Math.floor(pz);
                int g = cols.ground(bx, bz);
                double cost = AIR_COST;
                if (by <= g) {
                    if (guarded(cols, bx, by, bz, fy)) break;
                    cost = by > g - SOIL ? DIRT_COST : STONE_COST;
                    hit.add(key(bx, by, bz));
                }
                v -= cost * STEP;
            }
        }
        // The projectiles spread apart with distance, and blocks between their
        // paths stayed: posts and thin ridges standing in the blasted pool (the
        // user, 2026-12-10, seed 0 at -5794 76 -6925: "block columns not
        // broken"). A block with FILL_NEAR or more of its 6 neighbours hit goes
        // too (one pass over the hits as traced).
        java.util.HashSet<Long> cut = new java.util.HashSet<>(hit);
        for (long k : hit) {
            int x = kx(k), y = ky(k), z = kz(k);
            for (int n = 0; n < 6; n++) {
                int ax = x + DX6[n], ay = y + DY6[n], az = z + DZ6[n];
                long q = key(ax, ay, az);
                if (cut.contains(q) || ay > cols.ground(ax, az)) continue;
                int near = 0;
                for (int m = 0; m < 6; m++) if (hit.contains(key(ax + DX6[m], ay + DY6[m], az + DZ6[m]))) near++;
                if (near >= FILL_NEAR && !guarded(cols, ax, ay, az, fy)) cut.add(q);
            }
        }
        // No floating blocks (the user, 2026-12-10: "remove floating blocks
        // (totally disconnected ones) after the waterfall has been made"): in a
        // box FLOAT_MARGIN past the projectiles' reach, every solid block left
        // that no chain of solid blocks (6 sides) joins to the box's faces goes
        // too, unless it holds water back (guarded).
        int r = (int) Math.ceil(reach) + FLOAT_MARGIN;
        int bx0 = (int) Math.floor(ox) - r, bz0 = (int) Math.floor(oz) - r, by0 = fy - r;
        int n = 2 * r + 1;
        byte[] state = new byte[n * n * n];                                  // 0 open or cut, 1 solid, 2 joined to a face
        int[] queue = new int[n * n * n];
        int head = 0, tail = 0;
        for (int dz = 0; dz < n; dz++) for (int dx = 0; dx < n; dx++) {
            int g = cols.ground(bx0 + dx, bz0 + dz);
            for (int dy = 0; dy < n; dy++) {
                int y = by0 + dy;
                if (y > g || cut.contains(key(bx0 + dx, y, bz0 + dz))) continue;
                int c = (dy * n + dz) * n + dx;
                boolean face = dx == 0 || dz == 0 || dy == 0 || dx == n - 1 || dz == n - 1 || dy == n - 1;
                state[c] = (byte) (face ? 2 : 1);
                if (face) queue[tail++] = c;
            }
        }
        while (head < tail) {
            int c = queue[head++], dx = c % n, dz = (c / n) % n, dy = c / (n * n);
            for (int m = 0; m < 6; m++) {
                int ax = dx + DX6[m], ay = dy + DY6[m], az = dz + DZ6[m];
                if (ax < 0 || ay < 0 || az < 0 || ax >= n || ay >= n || az >= n) continue;
                int q = (ay * n + az) * n + ax;
                if (state[q] != 1) continue;
                state[q] = 2;
                queue[tail++] = q;
            }
        }
        for (int c = 0; c < state.length; c++) {
            if (state[c] != 1) continue;
            int x = bx0 + c % n, z = bz0 + (c / n) % n, y = by0 + c / (n * n);
            if (!guarded(cols, x, y, z, fy)) cut.add(key(x, y, z));
        }
        java.util.HashSet<Long> fill = smooth(cols, cut, bx0, by0, bz0, n, fy);
        int[][] out = new int[cut.size() + fill.size()][];
        int o = 0;
        for (long k : cut) out[o++] = new int[] {kx(k), ky(k), kz(k), ky(k) <= fy ? 1 : 0};
        for (long k : fill) out[o++] = new int[] {kx(k), ky(k), kz(k), 2};
        return out;
    }

    /**
     * One smoothing pass round the hollow (the user, 2026-12-10: "around
     * waterfalls do the following once: remove all blocks with 10 or less
     * neighbors (air, water and lava doesnt count); if an air block has 16 or
     * more neighbors, copy one of the neighbors into the empty space ... less
     * solitary blocks and holes"). Within SMOOTH_NEAR blocks of a blasted
     * block, all read from the ground as the blast left it (26 neighbours,
     * solid ones counted): a solid block with LONE_MAX or fewer goes (into
     * cut, unless guarded); an air block (not water) with HOLE_MIN or more is
     * filled: back out of cut if it was blasted, else returned to be filled
     * with a copy of a neighbour (the mod picks it).
     */
    private static java.util.HashSet<Long> smooth(Columns cols, java.util.HashSet<Long> cut, int bx0, int by0, int bz0, int n, int fy) {
        java.util.HashSet<Long> fill = new java.util.HashSet<>();
        int m = n + 2;                                                    // one block more each side, for the neighbours
        boolean[] solid = new boolean[m * m * m], wet = new boolean[m * m * m], near = new boolean[m * m * m];
        for (int dz = 0; dz < m; dz++) for (int dx = 0; dx < m; dx++) {
            int x = bx0 - 1 + dx, z = bz0 - 1 + dz;
            int g = cols.ground(x, z), w = cols.water(x, z);
            for (int dy = 0; dy < m; dy++) {
                int y = by0 - 1 + dy, c = (dy * m + dz) * m + dx;
                if (y <= g) {
                    if (cut.contains(key(x, y, z))) wet[c] = y <= fy;
                    else solid[c] = true;
                } else wet[c] = w != ColumnPatch.NO_WATER && y <= w;
            }
        }
        for (long k : cut) {
            int dx = kx(k) - bx0 + 1, dy = ky(k) - by0 + 1, dz = kz(k) - bz0 + 1;
            for (int ey = -SMOOTH_NEAR; ey <= SMOOTH_NEAR; ey++) for (int ez = -SMOOTH_NEAR; ez <= SMOOTH_NEAR; ez++) for (int ex = -SMOOTH_NEAR; ex <= SMOOTH_NEAR; ex++) {
                int ax = dx + ex, ay = dy + ey, az = dz + ez;
                if (ax < 1 || ay < 1 || az < 1 || ax > m - 2 || ay > m - 2 || az > m - 2) continue;
                near[(ay * m + az) * m + ax] = true;
            }
        }
        java.util.ArrayList<Long> remove = new java.util.ArrayList<>(), add = new java.util.ArrayList<>();
        for (int c = 0; c < near.length; c++) {
            if (!near[c] || (!solid[c] && wet[c])) continue;
            int dx = c % m, dz = (c / m) % m, dy = c / (m * m), count = 0;
            for (int ey = -1; ey <= 1; ey++) for (int ez = -1; ez <= 1; ez++) for (int ex = -1; ex <= 1; ex++)
                if ((ex | ey | ez) != 0 && solid[((dy + ey) * m + dz + ez) * m + dx + ex]) count++;
            int x = bx0 - 1 + dx, y = by0 - 1 + dy, z = bz0 - 1 + dz;
            if (solid[c] && count <= LONE_MAX && !guarded(cols, x, y, z, fy) && !besideStill(cols, x, y, z, fy)) remove.add(key(x, y, z));
            else if (!solid[c] && count >= HOLE_MIN) add.add(key(x, y, z));
        }
        for (long k : remove) cut.add(k);
        for (long k : add) if (!cut.remove(k)) fill.add(k);
        return fill;
    }

    /**
     * True if still water above fy stands beside (x, y, z) at its level. The
     * smoothing pass keeps such blocks even where the water pours over a lip
     * already (guarded lets those go): it took the bank beside the river at
     * the lip and the river spilled out sideways too.
     */
    private static boolean besideStill(Columns cols, int x, int y, int z, int fy) {
        for (int k = 0; k < 4; k++) {
            int ax = x + NX[k], az = z + NZ[k];
            int np = cols.pool(ax, az);
            if (np != ColumnPatch.NO_WATER && np > fy && y <= np && y > cols.ground(ax, az)) return true;
        }
        return false;
    }

    /** The smoothing pass (smooth): how far round the hollow, and its two thresholds (solid neighbours of 26). */
    static final int SMOOTH_NEAR = 2, LONE_MAX = 10, HOLE_MIN = 16;

    /** The floating-block check looks this many blocks past the projectiles' reach (trace). */
    static final int FLOAT_MARGIN = 2;
    /** A block with this many of its 6 neighbours blasted is blasted too (trace). */
    static final int FILL_NEAR = 4;
    private static final int[] DX6 = {1, -1, 0, 0, 0, 0}, DY6 = {0, 0, 1, -1, 0, 0}, DZ6 = {0, 0, 0, 0, 1, -1};

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    private static int kx(long k) { return (int) (k >> 38) << 6 >> 6; }
    private static int kz(long k) { return (int) (k >> 12 & 0x3FFFFFF) << 6 >> 6; }
    private static int ky(long k) { return (int) (k & 0xFFF) << 20 >> 20; }
    private static final int[] NX = {1, -1, 0, 0}, NZ = {0, 0, 1, -1};

    /** True if the solid block (x, y, z) must stay for a fall whose water stands at fy (see the class comment). */
    static boolean guarded(Columns cols, int x, int y, int z, int fy) {
        int pool = cols.pool(x, z);
        if (pool != ColumnPatch.NO_WATER && pool > fy && y > cols.ground(x, z) - BED_ROOF) return true;
        for (int k = 0; k < 4; k++) {
            int ax = x + NX[k], az = z + NZ[k];
            int ng = cols.ground(ax, az), nw = cols.water(ax, az), np = cols.pool(ax, az);
            if (y <= ng) continue;                                       // solid beside it
            boolean wet = nw != ColumnPatch.NO_WATER && y <= nw;
            // Higher water would pour in: still water, or flowing water lying
            // on its ground (a ramp). Not the falling water of a curtain, which
            // drops straight down (the user, 2026-12-10: guarded beside the
            // curtain, the hollow behind a fall stayed shut by "a wall of stone
            // 1 block thick").
            // Nor water that pours out already: a column of the upper river
            // standing over the pool with air, falling water or the pool's own
            // water on another side (seed 0 at -5795 -6916: guarded, the blocks
            // either side of it stood from the lip down to the pool's floor).
            if (wet && (y <= np ? np > fy && !spills(cols, ax, y, az, fy) : y <= ng + 1 && nw > fy)) return true;
            // (A block that would become water beside open air below the fall's
            // level, at first kept so the water could not pour out, left a
            // 1-block ridge between the blasted pool and a lower river beside it
            // (the user, 2026-12-10, seed 0 at -5794 76 -6925: "1-block wide
            // river banks inside the waterfall lake"). It goes: the pool may
            // spill over into the lower water.)
        }
        return false;
    }

    /** True if still water at level y of column (x, z) is open on one of its 4 sides at y to air, falling water or water no higher than fy. */
    private static boolean spills(Columns cols, int x, int y, int z, int fy) {
        for (int k = 0; k < 4; k++) {
            int ax = x + NX[k], az = z + NZ[k];
            if (y <= cols.ground(ax, az)) continue;
            int np = cols.pool(ax, az);
            if (np == ColumnPatch.NO_WATER || y > np || np <= fy) return true;
        }
        return false;
    }

    /** Column lookups through WorldModel.chunk, remembering the last chunk. */
    static final class Columns {
        final WorldModel model;
        ColumnPatch p;
        int pcx = Integer.MIN_VALUE, pcz;

        Columns(WorldModel model) {
            this.model = model;
        }

        private int index(int x, int z) {
            if ((x >> 4) != pcx || (z >> 4) != pcz || p == null) {
                pcx = x >> 4;
                pcz = z >> 4;
                p = model.chunk(pcx, pcz);
            }
            return ((z & 15) << 4) | (x & 15);
        }

        int ground(int x, int z) {
            int i = index(x, z);
            return p.groundY[i];
        }

        int water(int x, int z) {
            int i = index(x, z);
            return p.hasWater(i) ? p.waterY[i] : ColumnPatch.NO_WATER;
        }

        int pool(int x, int z) {
            int i = index(x, z);
            return p.hasWater(i) ? p.poolY[i] : ColumnPatch.NO_WATER;
        }
    }
}
