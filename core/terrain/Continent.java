package core.terrain;

import static core.util.Noise.smoothstep;

import core.rivers.FlowField;
import core.rivers.FlowRouter;
import core.util.Hash;
import core.util.Noise;
import java.util.ArrayList;
import java.util.List;

/**
 * One continent's macro terrain (TECTONICS-PLAN.md, "two-level hydrology").
 *
 * Plate continents cross region borders, so regions can no longer be built on
 * their own with sea all round. A continent is the connected land of the plate
 * field (Plates.cont > 0) on a coarse grid of CELL x CELL nodes (128 blocks at
 * xz scale 1). It is eroded as one piece, which gives:
 *   - a macro height: the ground regions pin their border bands to, so both
 *     sides of a border agree;
 *   - trunk drainage: where its flow crosses a region border is a gate, an
 *     outlet for the region upstream and an inlet (with the water arriving)
 *     for the region downstream.
 *
 * Pure function of (seed, plates, any land cell of it); the same continent is
 * found from every one of its cells (canonical key = its smallest cell).
 * Coordinates: global node indices as Plates uses them; region rx spans gi in
 * [rx * n, rx * n + n).
 */
public final class Continent {
    /** Coarse cell size, nodes. Must divide regionCells. */
    public static final int CELL = 8;
    /** Largest continent, cells (above this the flood stops: one continent of at most ~700 x 700 cells = 90 km). */
    static final int MAX_CELLS = 500_000;
    static final int PAD = 2;
    static final int EROSION_ITERATIONS = 12;

    /** Bounding box in cells (inclusive low corner) and grid size (square, padded with sea). */
    public final long a0, b0;
    public final int w;
    /** Canonical key (smallest cell) and size in land cells. */
    public final long key;
    public final int cells;
    /** Macro height per cell, base blocks (< 0 sea), and the drainage. */
    public final float[] height, uplift;
    public final FlowField flow;
    /** Where the drainage crosses a region border. */
    public final List<Gate> gates = new ArrayList<>();

    /** A crossing of the trunk drainage over a region border. */
    public record Gate(long fromA, long fromB, long toA, long toB, double discharge, double level) {}

    private Continent(long a0, long b0, int w, long key, int cells, float[] height, float[] uplift, FlowField flow) {
        this.a0 = a0; this.b0 = b0; this.w = w; this.key = key; this.cells = cells;
        this.height = height; this.uplift = uplift; this.flow = flow;
    }

    static double cellCont(Plates p, long a, long b, Plates.Sample s) {
        return p.sample((a + 0.5) * CELL, (b + 0.5) * CELL, s).cont;
    }

    /** As above, an enclosed sea counted as land (PlateWorld.pocketCont; pw null: as above). */
    static double cellCont(PlateWorld pw, Plates p, long a, long b, Plates.Sample s) {
        double c = cellCont(p, a, b, s);
        return pw == null ? c : pw.pocketCont(c, (long) Math.floor((a + 0.5) * CELL), (long) Math.floor((b + 0.5) * CELL));
    }

    /** The continent holding land cell (a, b), or null if that cell is sea. */
    public static Continent build(long seed, Plates p, long a, long b, int regionCells) {
        return build(seed, p, a, b, regionCells, null);
    }

    /** As above; pw: enclosed seas are land (PlateWorld.pocketCont). */
    public static Continent build(long seed, Plates p, long a, long b, int regionCells, PlateWorld pw) {
        Plates.Sample s = new Plates.Sample();
        if (cellCont(pw, p, a, b, s) <= 0) return null;
        // Flood the land (8 neighbours, as the flow router) from (a, b).
        java.util.HashMap<Long, Float> land = new java.util.HashMap<>();
        java.util.ArrayDeque<long[]> queue = new java.util.ArrayDeque<>();
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        queue.add(new long[] {a, b});
        seen.add(pack(a, b));
        long minA = a, maxA = a, minB = b, maxB = b, key = pack(a, b);
        while (!queue.isEmpty() && land.size() < MAX_CELLS) {
            long[] c = queue.poll();
            double v = cellCont(pw, p, c[0], c[1], s);
            if (v <= 0) continue;
            land.put(pack(c[0], c[1]), (float) v);
            minA = Math.min(minA, c[0]); maxA = Math.max(maxA, c[0]);
            minB = Math.min(minB, c[1]); maxB = Math.max(maxB, c[1]);
            long k = pack(c[0], c[1]);
            if (c[1] < unpackB(key) || (c[1] == unpackB(key) && c[0] < unpackA(key))) key = k;
            for (int db = -1; db <= 1; db++) for (int da = -1; da <= 1; da++) {
                long na = c[0] + da, nb = c[1] + db, nk = pack(na, nb);
                if (seen.add(nk)) queue.add(new long[] {na, nb});
            }
        }
        long ga0 = minA - PAD, gb0 = minB - PAD;
        int w = (int) Math.max(maxA - minA, maxB - minB) + 1 + 2 * PAD;
        int nn = w * w;
        float[] h = new float[nn], up = new float[nn], precip = new float[nn];
        java.util.Arrays.fill(h, -1f);
        java.util.Arrays.fill(precip, 1f);
        for (var e : land.entrySet()) {
            long ca = unpackA(e.getKey()), cb = unpackB(e.getKey());
            int i = (int) (ca - ga0), j = (int) (cb - gb0), k = j * w + i;
            double c = e.getValue(), gi = (ca + 0.5) * CELL, gj = (cb + 0.5) * CELL;
            p.sample(gi, gj, s);
            up[k] = (float) macroUplift(seed, p, s, c, gi, gj);
            h[k] = (float) Math.max(0.3, 1.0 + 45.0 * Math.min(1.0, c) + 5.0 * Noise.fbm(seed + 14, gi / 24.0, gj / 24.0, 4));
        }
        long salt = Hash.of(seed, key, 0x434F4E54L) | 1L;
        Erosion.run(w, h, up, precip, EROSION_ITERATIONS, salt, CELL);
        FlowField f = FlowRouter.route(w, w, h, salt);
        FlowRouter.accumulate(f, precip);
        Continent cont = new Continent(ga0, gb0, w, key, land.size(), h, up, f);
        cont.findGates(regionCells);
        return cont;
    }

    /**
     * Uplift on the macro grid: low on plains, a belt along converging
     * boundaries (TECTONICS-PLAN.md step 3 refines this: asymmetric belts,
     * plateaus behind collisions, rifts).
     */
    static double macroUplift(long seed, Plates p, Plates.Sample s, double cont, double gi, double gj) {
        return Boundaries.uplift(seed, p, s, cont, gi, gj);
    }

    private void findGates(int regionCells) {
        int per = regionCells / CELL;
        for (int c = 0; c < w * w; c++) {
            int r = flow.receiver[c];
            if (r < 0 || height[c] < 0 || flow.isOcean(r)) continue;
            long ca = a0 + c % w, cb = b0 + c / w, ra = a0 + r % w, rb = b0 + r / w;
            if (Math.floorDiv(ca, per) == Math.floorDiv(ra, per) && Math.floorDiv(cb, per) == Math.floorDiv(rb, per)) continue;
            gates.add(new Gate(ca, cb, ra, rb, flow.discharge[c], Math.min(height[c], Math.max(0, height[r]))));
        }
    }

    /** Macro height at cell (a, b) of this continent, or NaN outside its grid. */
    public double heightAt(long a, long b) {
        long i = a - a0, j = b - b0;
        if (i < 0 || j < 0 || i >= w || j >= w) return Double.NaN;
        return height[(int) (j * w + i)];
    }

    public double dischargeAt(long a, long b) {
        long i = a - a0, j = b - b0;
        if (i < 0 || j < 0 || i >= w || j >= w) return 0;
        int k = (int) (j * w + i);
        return height[k] < 0 ? 0 : flow.discharge[k];
    }

    /** The cell that cell (a, b) drains to, {a, b}, or null (sea, off the grid, or not this continent's land). */
    public long[] receiverOf(long a, long b) {
        long i = a - a0, j = b - b0;
        if (i < 0 || j < 0 || i >= w || j >= w) return null;
        int k = (int) (j * w + i), r = flow.receiver[k];
        if (height[k] < 0 || r < 0) return null;
        return new long[] {a0 + r % w, b0 + r / w};
    }

    static long pack(long a, long b) { return (a << 32) ^ (b & 0xffffffffL); }
    static long unpackA(long k) { return k >> 32; }
    static long unpackB(long k) { return (int) k; }
}
