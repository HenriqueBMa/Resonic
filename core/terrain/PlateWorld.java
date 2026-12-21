package core.terrain;

import static core.util.Noise.smoothstep;

import java.util.ArrayList;
import java.util.List;

/**
 * The plate-continent world of one (seed, settings) (WorldSettings.plateContinents;
 * TECTONICS-PLAN.md step 2): the plate field, the continents built so far,
 * and the global functions regions pin their borders to.
 *
 * THE BORDER RING. A region's outer EDGE_RING rows of nodes and every virtual
 * node beyond its grid take edgeHeight, a function of global node indices
 * only. The B-spline at a region border reads two nodes on each side, all of
 * them ring or virtual nodes, so both regions draw the same ground there.
 * edgeHeight is the continent's macro height (Continent) on land, the shelf
 * and sea floor formula at sea.
 *
 * Thread-safe: continents are built under a lock and cached.
 */
public final class PlateWorld {
    /** Rows of nodes along each region border pinned to edgeHeight. */
    public static final int EDGE_RING = 2;

    final long seed;
    final WorldSettings s;
    final Plates plates;
    /** The volcanoes (step 4), added to the ground after the erosion. */
    final Volcanoes volcanoes;
    private final List<Continent> built = new ArrayList<>();
    /** Sea cells already looked up (no continent), keyed by Continent.pack. */
    private final java.util.Set<Long> seaCells = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private PlateWorld(long seed, WorldSettings s) {
        this.seed = seed;
        this.s = s;
        this.plates = new Plates(seed, s.regionCells);
        this.volcanoes = new Volcanoes(seed, plates, this);
    }

    private static final java.util.Map<WorldSettings, java.util.Map<Long, PlateWorld>> WORLDS = new java.util.WeakHashMap<>();

    /** The plate world of (seed, settings); the same object for the same pair. */
    public static PlateWorld of(long seed, WorldSettings s) {
        synchronized (WORLDS) {
            return WORLDS.computeIfAbsent(s, k -> new java.util.HashMap<>()).computeIfAbsent(seed, k -> new PlateWorld(seed, s));
        }
    }

    public Plates plates() { return plates; }

    /** The continent holding coarse cell (a, b), or null if it is sea. */
    public Continent continentAt(long a, long b) {
        long key = Continent.pack(a, b);
        if (seaCells.contains(key)) return null;
        synchronized (built) {
            for (Continent c : built) {
                double h = c.heightAt(a, b);
                if (!Double.isNaN(h) && h >= 0) return c;
            }
            Continent c = Continent.build(seed, plates, a, b, s.regionCells, this);
            if (c == null) { seaCells.add(key); return null; }
            built.add(c);
            return c;
        }
    }

    /** Continentalness at global node (gi, gj) (its centre), as RegionLayout gives in plate mode: an enclosed sea is land (pocket). */
    public double cont(long gi, long gj) {
        return pocketCont(plates.sample(gi + 0.5, gj + 0.5, null).cont, gi, gj);
    }

    // ------------------------------------------------------------------------
    // Enclosed seas are lakes
    // ------------------------------------------------------------------------

    /**
     * Enclosed seas (WorldSettings.inlandSeaLakes; the user, 2026-12-04: "i keep
     * seeing very large river basins flow into a tiny ocean, avoid placing
     * oceans at all in land so they can treated as the sea level lakes they
     * are and fill up and perhaps overflow apropriately"). A patch of sea
     * (continentalness <= 0, 8 neighbours) with no water deeper than
     * POCKET_DEEP and at most POCKET_CAP nodes is not sea but land
     * (continentalness POCKET_CONT, everywhere: RegionLayout, the erosion grids,
     * the halo, the macro grid), its ground a shallow bowl just under the
     * lowest land (pocketFloor), so the rivers find a hollow there: it fills
     * as far as its rain and rivers allow against evaporation, like any lake,
     * and spills over its lowest rim towards the sea when full. Both properties
     * belong to the whole patch, so every region decides alike.
     * (Until then, the same day: such patches up to 2500 nodes stayed sea in
     * shape and level but were drawn as lakes; rivers still ended in them.)
     */
    static final double POCKET_CONT = 0.02, POCKET_DEEP = -0.3;
    static final int POCKET_CAP = 30000, POCKET_TILE = 128;
    private static final int[] POCKET_DX = {1, 1, 0, -1, -1, -1, 0, 1}, POCKET_DZ = {0, 1, 1, 1, 0, -1, -1, -1};

    double pocketCont(double c, long gi, long gj) {
        return c <= 0 && c > POCKET_DEEP && s.inlandSeaLakes && isPocket(gi, gj) ? POCKET_CONT : c;
    }

    /** The ground of enclosed-sea node (gi, gj), base blocks: 0.29 at its shore down to 0 where the sea was deepest (POCKET_DEEP). */
    double pocketFloor(long gi, long gj) {
        double c = plates.sample(gi + 0.5, gj + 0.5, null).cont;
        return 0.29 * (1.0 - Math.min(1.0, Math.max(0.0, c / POCKET_DEEP)));
    }

    /** How deep enclosed-sea node (gi, gj) is for the river network (RegionGenerator.network: its lake), base blocks: 1.5 at the shore to 11.5 where the sea was deepest. */
    double pocketDepth(long gi, long gj) {
        double c = plates.sample(gi + 0.5, gj + 0.5, null).cont;
        return -(1.5 + 10.0 * Math.min(1.0, Math.max(0.0, c / POCKET_DEEP)));
    }

    /**
     * The bed of enclosed-sea node (gi, gj) under what volcanoes build on it, base
     * blocks (as pocketDepth), or NaN where it is no pocket or a volcano has buried
     * it: the ground is then the land as it is (low ground under the edifice). The
     * cone stands on the bowl's floor and the bowl fades out under it, gone where
     * the edifice adds as much as the bowl is deep, so the ground runs on smoothly
     * into the cone. The bed was cut into the finished cone until 2026-12-18, a pit
     * 80 blocks deep on the flank of an active stratovolcano holding sea water at
     * the bottom (the user, seed -83105438048507480 at 8938 7060: "shouldn't the
     * active volcano have filled this lake?").
     */
    double pocketBed(long gi, long gj) {
        if (!isPocket(gi, gj)) return Double.NaN;
        double depth = pocketDepth(gi, gj), v = volcanoes.heightAt(gi + 0.5, gj + 0.5);
        if (v >= -depth) return Double.NaN;
        return v <= 0 ? depth + v : depth * (1 - smoothstep(0, -depth, v)) + v;
    }

    /**
     * What is known of global node (gi, gj): 0 not yet, 1 in an enclosed sea, 2 a
     * sea node that is not (POCKET_STATE_TILE tiles, cached). Land is not stored.
     */
    private final java.util.LinkedHashMap<Long, byte[]> pocketState = new java.util.LinkedHashMap<>(256, 0.75f, true);
    static final int POCKET_STATE_TILE = 128, POCKET_STATE_KEPT = 2048;

    private byte[] stateTile(long gi, long gj, boolean make) {
        long key = Continent.pack(Math.floorDiv(gi, POCKET_STATE_TILE), Math.floorDiv(gj, POCKET_STATE_TILE));
        synchronized (pocketState) {
            byte[] t = pocketState.get(key);
            if (t == null && make) {
                t = new byte[POCKET_STATE_TILE * POCKET_STATE_TILE];
                pocketState.put(key, t);
                while (pocketState.size() > POCKET_STATE_KEPT) pocketState.remove(pocketState.keySet().iterator().next());
            }
            return t;
        }
    }

    private int stateAt(long gi, long gj) {
        byte[] t = stateTile(gi, gj, false);
        return t == null ? 0 : t[(int) (Math.floorMod(gj, POCKET_STATE_TILE) * POCKET_STATE_TILE + Math.floorMod(gi, POCKET_STATE_TILE))];
    }

    private void setState(long gi, long gj, int v) {
        stateTile(gi, gj, true)[(int) (Math.floorMod(gj, POCKET_STATE_TILE) * POCKET_STATE_TILE + Math.floorMod(gi, POCKET_STATE_TILE))] = (byte) v;
    }

    /**
     * Whether sea node (gi, gj) lies in an enclosed sea (see POCKET_CONT): its
     * sea patch (8 neighbours, plates continentalness <= 0) holds no water
     * deeper than POCKET_DEEP and at most POCKET_CAP nodes. The patch is flooded
     * from the node, globally, only until that is decided (the first deep node,
     * the cap, or a node already known), and every node it reached is cached
     * with the answer: they are all the same patch. Until 2026-12-04 whole
     * POCKET_TILE tiles were sampled and flooded (mostly land: 13 % of making a
     * region; the user: "speed up /resonic map again"); same answers.
     */
    boolean isPocket(long gi, long gj) {
        int st = stateAt(gi, gj);
        if (st != 0) return st == 1;
        Plates.Sample smp = new Plates.Sample();
        double c0 = plates.sample(gi + 0.5, gj + 0.5, smp).cont;
        if (c0 > 0) return false;
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<long[]> queue = new java.util.ArrayDeque<>();
        seen.add(Continent.pack(gi, gj));
        queue.add(new long[] {gi, gj});
        boolean pocket = c0 > POCKET_DEEP;
        flood:
        while (pocket && !queue.isEmpty()) {
            long[] c = queue.poll();
            for (int k = 0; k < 8; k++) {
                long ni = c[0] + POCKET_DX[k], nj = c[1] + POCKET_DZ[k], nk = Continent.pack(ni, nj);
                if (seen.contains(nk)) continue;
                int ks = stateAt(ni, nj);
                if (ks != 0) { pocket = ks == 1; break flood; }       // a sea node already decided: the same patch
                double v = plates.sample(ni + 0.5, nj + 0.5, smp).cont;
                if (v > 0) continue;
                seen.add(nk);
                if (v <= POCKET_DEEP || seen.size() > POCKET_CAP) { pocket = false; break flood; }
                queue.add(new long[] {ni, nj});
            }
        }
        for (long q : seen) setState(Continent.unpackA(q), Continent.unpackB(q), pocket ? 1 : 2);
        return pocket;
    }
    /**
     * Where the land at global node (gi, gj) reaches the sea by the continent's
     * macro drainage (Continent.receiverOf, global): the centre of the last
     * land cell, global nodes; the node itself where it is no continent's land.
     * Every region finds the same mouth for the same place (Coast.skipBasins).
     */
    double[] macroMouth(double gi, double gj) {
        long a = (long) Math.floor(gi / Continent.CELL), b = (long) Math.floor(gj / Continent.CELL);
        Continent c = continentAt(a, b);
        if (c == null) return new double[] {gi, gj};
        for (int step = 0; step < 100000; step++) {
            long[] r = c.receiverOf(a, b);
            if (r == null) break;
            double hr = c.heightAt(r[0], r[1]);
            if (Double.isNaN(hr) || hr < 0) break;
            a = r[0]; b = r[1];
        }
        return new double[] {(a + 0.5) * Continent.CELL, (b + 0.5) * Continent.CELL};
    }

    /**
     * The coast's raise carried inland on the continent's macro grid (Coast.platesRaise),
     * per cell: [0] the raise (base blocks), [1] 1 where its basin is kept.
     * Coast.baseRaise at every land cell (distance to the sea in cells, no cliff
     * field), carried up the macro drainage so no cell stands under the one it
     * drains to (DRAIN_FALL per node, jittered), then whole macro basins
     * skipped by the noise at their mouth (WorldSettings.fewerPlateaus), as
     * Coast.skipBasins does on a region's grid. Global: the same for every region.
     */
    private final java.util.Map<Continent, float[][]> macroRaise = new java.util.IdentityHashMap<>();

    private float[][] macroRaiseOf(Continent c) {
        synchronized (macroRaise) {
            float[][] r = macroRaise.get(c);
            if (r != null) return r;
        }
        int w = c.w, nn = w * w, C = Continent.CELL;
        float[] H = c.height;
        int[] dist = new int[nn];
        java.util.Arrays.fill(dist, Integer.MAX_VALUE);
        int[] queue = new int[nn];
        int head = 0, tail = 0;
        for (int k = 0; k < nn; k++) if (H[k] < 0) { dist[k] = 0; queue[tail++] = k; }
        while (head < tail) {
            int k = queue[head++], i = k % w, j = k / w;
            for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                int ii = i + di, jj = j + dj;
                if (ii < 0 || jj < 0 || ii >= w || jj >= w) continue;
                int q = jj * w + ii;
                if (dist[q] != Integer.MAX_VALUE) continue;
                dist[q] = dist[k] + 1;
                queue[tail++] = q;
            }
        }
        int R = (int) Math.ceil(Coast.MOUNTAIN_REACH / C);
        double t = Coast.threshold(s.cliffShare);
        float[] o = new float[nn], keep = new float[nn];
        boolean on = s.cliffShare > 0 && s.cliffHeight > 0;
        for (int k = 0; k < nn; k++) {
            keep[k] = 1;
            if (H[k] < 0 || !on) continue;
            int i = k % w, j = k / w;
            double near = 0;
            for (int jj = Math.max(0, j - R); jj <= Math.min(w - 1, j + R); jj++)
                for (int ii = Math.max(0, i - R); ii <= Math.min(w - 1, i + R); ii++) near = Math.max(near, 170.0 * c.uplift[jj * w + ii]);
            double gx = (c.a0 + i + 0.5) * C, gz = (c.b0 + j + 0.5) * C, d = Math.max(0.5, (dist[k] - 0.5) * C);
            o[k] = (float) Coast.baseRaise(seed, s, t, gx, gz, d, Double.NaN, near);
        }
        core.rivers.FlowField f = c.flow;
        int[] mouth = new int[nn];
        java.util.Arrays.fill(mouth, -1);
        for (int k : f.order) {                                              // receivers before donors
            int r = f.receiver[k];
            mouth[k] = r < 0 || f.isOcean(r) || H[r] < 0 || mouth[r] < 0 ? k : mouth[r];
            if (r < 0 || f.isOcean(r) || H[r] < 0 || H[k] < 0) continue;
            double jitter = 0.5 + core.util.Hash.unit(core.util.Hash.of(seed ^ 0x4D44524EL, c.a0 + k % w, c.b0 + k / w));
            float need = (float) (o[r] - (H[k] - H[r]) + Coast.DRAIN_FALL * C * jitter);
            if (o[k] < need) o[k] = need;
        }
        if (s.fewerPlateaus) {
            for (int k = 0; k < nn; k++) {
                if (H[k] < 0 || mouth[k] < 0) continue;
                int q = mouth[k];
                double gx = (c.a0 + q % w + 0.5) * C, gz = (c.b0 + q / w + 0.5) * C;
                if (core.util.Noise.simplex(seed + 89, gx / Coast.SKIP_NODES, gz / Coast.SKIP_NODES) < Coast.SKIP_BELOW) { o[k] = 0; keep[k] = 0; }
            }
        }
        float[][] out = {o, keep};
        synchronized (macroRaise) {
            float[][] prev = macroRaise.putIfAbsent(c, out);
            return prev != null ? prev : out;
        }
    }

    /**
     * The raise carried inland at global node position (gx, gz) (base blocks):
     * bilinear over the macro cells' (macroRaiseOf), so where a raised basin
     * meets one left low the ground ramps down over a whole cell. In about a
     * third of the land (a noise RAMP_SHARP_NODES across) that ramp is a step
     * instead, RAMP_STEP_NODES wide, along a line wobbling RAMP_WOBBLE nodes
     * about the cells' border (the user, 2026-12-10: "too many plateaus end in
     * a slope, this makes waterfalls quite rare, a few more of them can stop
     * more abruptly"): a river crossing it drops in one waterfall
     * (RiverNetwork.FALL_MIN) instead of a staircase of small steps.
     */
    static final double RAMP_SHARP_NODES = 40, RAMP_SHARP_FROM = 0.1, RAMP_STEP_NODES = 2.0, RAMP_WOBBLE = 2.5;

    double macroRaiseAt(double gx, double gz) {
        double sharp = smoothstep(RAMP_SHARP_FROM, RAMP_SHARP_FROM + 0.2, core.util.Noise.simplex(seed + 0x5348L, gx / RAMP_SHARP_NODES, gz / RAMP_SHARP_NODES));
        if (sharp > 0) {
            gx += sharp * RAMP_WOBBLE * core.util.Noise.fbm(seed + 0x5749L, gx / 6.0, gz / 6.0, 2);
            gz += sharp * RAMP_WOBBLE * core.util.Noise.fbm(seed + 0x575AL, gx / 6.0, gz / 6.0, 2);
        }
        double u = gx / Continent.CELL - 0.5, v = gz / Continent.CELL - 0.5;
        long a = (long) Math.floor(u), b = (long) Math.floor(v);
        double fx = u - a, fz = v - b, sum = 0;
        if (sharp > 0) {
            double half = 0.5 * RAMP_STEP_NODES / Continent.CELL;
            fx += sharp * (smoothstep(0.5 - half, 0.5 + half, fx) - fx);
            fz += sharp * (smoothstep(0.5 - half, 0.5 + half, fz) - fz);
        }
        for (int db = 0; db <= 1; db++) for (int da = 0; da <= 1; da++) {
            Continent c = continentAt(a + da, b + db);
            if (c == null) continue;
            int i = (int) (a + da - c.a0), j = (int) (b + db - c.b0);
            if (i < 0 || j < 0 || i >= c.w || j >= c.w) continue;
            sum += macroRaiseOf(c)[0][j * c.w + i] * (da == 0 ? 1 - fx : fx) * (db == 0 ? 1 - fz : fz);
        }
        return sum;
    }

    /** Whether the macro basin holding global node position (gx, gz) keeps its raise (macroRaiseOf); true off any continent. */
    boolean macroKeep(double gx, double gz) {
        long a = (long) Math.floor(gx / Continent.CELL), b = (long) Math.floor(gz / Continent.CELL);
        Continent c = continentAt(a, b);
        if (c == null) return true;
        int i = (int) (a - c.a0), j = (int) (b - c.b0);
        if (i < 0 || j < 0 || i >= c.w || j >= c.w) return true;
        return macroRaiseOf(c)[1][j * c.w + i] != 0;
    }

    /** Macro ground at global node (gi, gj), base blocks before shaping (>= 0.3; 0 for no land). Bilinear over cell centres. */
    double macroBase(long gi, long gj) {
        double u = (gi + 0.5) / Continent.CELL - 0.5, v = (gj + 0.5) / Continent.CELL - 0.5;
        long a = (long) Math.floor(u), b = (long) Math.floor(v);
        double fx = u - a, fz = v - b, sum = 0;
        for (int db = 0; db <= 1; db++) for (int da = 0; da <= 1; da++) {
            Continent c = continentAt(a + da, b + db);
            double h = c == null ? 0 : Math.max(0, c.heightAt(a + da, b + db));
            sum += h * (da == 0 ? 1 - fx : fx) * (db == 0 ? 1 - fz : fz);
        }
        // Hills: the macro grid is 8 nodes coarse and its height follows the
        // valley floors, so the ring alone would be a smooth strip along every
        // border. A global ridged noise about 6 nodes across, up to RING_HILLS
        // of the ground's height above the sea, stands in for the eroded hills.
        double hills = Math.min(RING_HILLS_MAX, RING_HILLS * sum)
            * (core.util.Noise.ridged(seed + 331, (gi + 0.5) / 6.0, (gj + 0.5) / 6.0, 3) - 0.35);
        // Lift: the region's own erosion leaves its ground about RING_LIFT above the
        // macro grid's (measured, seed 12345, two land regions: +15.6 .. +19
        // at every macro height), fading out to the coast.
        double lift = RING_LIFT * smoothstep(0.0, RING_LIFT_CONT, cont(gi, gj));
        return Math.max(0.3, sum + hills + lift);
    }

    static final double RING_LIFT = 16, RING_LIFT_CONT = 0.25;

    /** Ring hills: share of the macro height above the sea, and the most (base blocks). */
    static final double RING_HILLS = 0.35, RING_HILLS_MAX = 30;

    /** Land shaping of RegionGenerator step 4 (mountain height, soft cap, y scale), base blocks in, final blocks out. */
    double shape(double v) {
        if (v > 30) v = 30 + (v - 30) * s.mountainHeight;
        double cap = s.heightCapBase, knee = 0.72 * cap;
        if (v > knee) v = knee + (cap - knee) * (1.0 - StrictMath.exp(-(v - knee) / (cap - knee)));
        return s.limitDepth(v * s.yScale);
    }

    // ------------------------------------------------------------------------
    // Blending neighbouring regions' erosion
    // ------------------------------------------------------------------------

    /** Half-width of the cross-fade at a region border, nodes (well inside RegionGenerator.MARGIN). */
    static final double BLEND = 16;
    /** Extended erosions kept (1.6 MB each at 512 nodes). */
    static final int ERODED_KEEP = 49;

    private final java.util.LinkedHashMap<Long, java.util.concurrent.CompletableFuture<RegionGenerator.Extended>> eroded =
        new java.util.LinkedHashMap<>(32, 0.75f, true);

    /** Erodes region (rx, rz) and its 8 neighbours (eroded), the missing ones in parallel. */
    void erodeAround(int rx, int rz) {
        java.util.List<int[]> l = new java.util.ArrayList<>();
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) l.add(new int[] {rx + dx, rz + dz});
        l.parallelStream().forEach(q -> eroded(q[0], q[1]));
    }

    /** RegionGenerator.erodeExtended of region (rx, rz), cached; concurrent askers wait for one computation. */
    RegionGenerator.Extended eroded(int rx, int rz) {
        long key = ((long) rx << 32) ^ (rz & 0xffffffffL);
        java.util.concurrent.CompletableFuture<RegionGenerator.Extended> f, mine = null;
        synchronized (eroded) {
            f = eroded.get(key);
            if (f == null) {
                f = mine = new java.util.concurrent.CompletableFuture<>();
                eroded.put(key, f);
                while (eroded.size() > ERODED_KEEP) {
                    var it = eroded.entrySet().iterator();
                    it.next();
                    it.remove();
                }
            }
        }
        if (mine != null) {
            try {
                mine.complete(RegionGenerator.erodeExtended(seed, s, this, rx, rz));
            } catch (RuntimeException | Error e) {
                synchronized (eroded) { eroded.remove(key); }
                mine.completeExceptionally(e);
                throw e;
            }
        }
        return f.join();
    }

    /** Region grounds kept (RegionGenerator.Ground, about 12 MB each at 512 nodes): a region's network reads its 8 neighbours'. */
    static final int GROUND_KEEP = 18;

    private final java.util.LinkedHashMap<Long, java.util.concurrent.CompletableFuture<RegionGenerator.Ground>> grounds =
        new java.util.LinkedHashMap<>(32, 0.75f, true);

    /**
     * The Grounds of region (rx, rz) and its 8 neighbours, [dz + 1][dx + 1],
     * the missing ones made in parallel. Each is made once (cached), so a
     * region's ground is the same object whichever network reads it.
     */
    RegionGenerator.Ground[][] groundAround(int rx, int rz) {
        RegionGenerator.Ground[][] out = new RegionGenerator.Ground[3][3];
        java.util.stream.IntStream.range(0, 9).parallel().forEach(q -> out[q / 3][q % 3] = ground(rx + q % 3 - 1, rz + q / 3 - 1));
        return out;
    }

    /** RegionGenerator.ground of region (rx, rz), cached; concurrent askers wait for one computation. */
    RegionGenerator.Ground ground(int rx, int rz) {
        long key = ((long) rx << 32) ^ (rz & 0xffffffffL);
        java.util.concurrent.CompletableFuture<RegionGenerator.Ground> f, mine = null;
        synchronized (grounds) {
            f = grounds.get(key);
            if (f == null) {
                f = mine = new java.util.concurrent.CompletableFuture<>();
                grounds.put(key, f);
                while (grounds.size() > GROUND_KEEP) {
                    var it = grounds.entrySet().iterator();
                    it.next();
                    it.remove();
                }
            }
        }
        if (mine != null) {
            try {
                mine.complete(RegionGenerator.ground(seed, s, this, rx, rz));
            } catch (RuntimeException | Error e) {
                synchronized (grounds) { grounds.remove(key); }
                mine.completeExceptionally(e);
                throw e;
            }
        }
        return f.join();
    }

    /**
     * Ground at global node (gi, gj) before shaping (base blocks; sea below 0):
     * the region's extended erosion, cross-faded with the neighbour's over
     * BLEND nodes either side of each border (separately in x and z, so at a
     * corner four regions share). Global: every region computes the same.
     */
    double blendedBase(long gi, long gj) {
        int n = s.regionCells, m = RegionGenerator.MARGIN, w = n + 2 * m;
        int[] cx = new int[2], cz = new int[2];
        double[] wx = new double[2], wz = new double[2];
        axis(gi, n, cx, wx);
        axis(gj, n, cz, wz);
        double sum = 0;
        for (int b = 0; b < 2; b++) {
            if (wz[b] <= 0) continue;
            for (int a = 0; a < 2; a++) {
                if (wx[a] <= 0) continue;
                float[] e = eroded(cx[a], cz[b]).h();
                int i = (int) (gi - ((long) cx[a] * n - m)), j = (int) (gj - ((long) cz[b] * n - m));
                sum += wx[a] * wz[b] * e[j * w + i];
            }
        }
        return sum;
    }

    /** Along one axis: the region column of g and its nearer neighbour, with their cross-fade weights. */
    private static void axis(long g, int n, int[] c, double[] wgt) {
        int r = (int) Math.floorDiv(g, (long) n);
        double t = g + 0.5 - (double) r * n;                     // position inside the region, 0 .. n
        int other = t < 0.5 * n ? r - 1 : r + 1;
        double d = t < 0.5 * n ? t : t - n;                      // signed distance from the nearer border, + inside
        double own = t < 0.5 * n ? smoothstep(-BLEND, BLEND, d) : smoothstep(-BLEND, BLEND, -d);
        c[0] = r; wgt[0] = own;
        c[1] = other; wgt[1] = 1.0 - own;
    }

    /** Sea floor at global node (gi, gj), base blocks: the plain floor with ridges and trenches (Boundaries). */
    double floorBase(long gi, long gj) {
        return floorBase(gi, gj, plates.sample(gi + 0.5, gj + 0.5, null));
    }

    /** floorBase from the plates' sample p at the node's centre. */
    double floorBase(long gi, long gj, Plates.Sample p) {
        double floor = RegionLayout.oceanFloorBase(seed, gi, gj, s.deepOceans) * s.oceanDepth;
        return Boundaries.seaFloor(seed, plates, p, floor, -RegionLayout.DEEP_FLOOR_MAX * s.oceanDepth);
    }

    /**
     * The humidity walk's view past its grid (ClimateModel.humidity): continentalness
     * (enclosed seas as land) and 170 x uplift (0 at sea) at global nodes (a x step,
     * b x step) for a in a0 .. a0 + w - 1, b in b0 .. b0 + w - 1 (step
     * ClimateModel.PAD_STEP), into c and r (w x w). On one global grid, so every
     * region and erosion grid reads the same points, and cached by PAD_TILE tiles:
     * the walk looks about 1000 nodes upwind, so neighbours' views overlap almost
     * wholly (the user, 2026-12-04: "speed up /resonic map again"; until then each
     * grid sampled the plates afresh on a grid of its own offset).
     */
    void pad(long a0, long b0, int w, float[] c, float[] r) {
        int T = PAD_TILE;
        for (long tb = Math.floorDiv(b0, T); tb <= Math.floorDiv(b0 + w - 1, T); tb++) {
            for (long ta = Math.floorDiv(a0, T); ta <= Math.floorDiv(a0 + w - 1, T); ta++) {
                float[] tile = padTile(ta, tb);
                for (int j = 0; j < T; j++) {
                    long b = tb * T + j - b0;
                    if (b < 0 || b >= w) continue;
                    for (int i = 0; i < T; i++) {
                        long a = ta * T + i - a0;
                        if (a < 0 || a >= w) continue;
                        int k = (int) (b * w + a);
                        c[k] = tile[j * T + i];
                        r[k] = tile[T * T + j * T + i];
                    }
                }
            }
        }
    }

    static final int PAD_TILE = 64, PAD_TILES_KEPT = 1024;
    private final java.util.LinkedHashMap<Long, float[]> padTiles = new java.util.LinkedHashMap<>(256, 0.75f, true);

    private float[] padTile(long ta, long tb) {
        long key = Continent.pack(ta, tb);
        float[] tile;
        synchronized (padTiles) { tile = padTiles.get(key); }
        if (tile != null) return tile;
        int T = PAD_TILE, step = ClimateModel.PAD_STEP;
        tile = new float[2 * T * T];
        Plates.Sample smp = new Plates.Sample();
        for (int j = 0; j < T; j++) for (int i = 0; i < T; i++) {
            long gi = (ta * T + i) * step, gj = (tb * T + j) * step;
            double gx = gi + 0.5, gz = gj + 0.5;
            plates.sample(gx, gz, smp);
            double c = pocketCont(smp.cont, gi, gj);
            tile[j * T + i] = (float) c;
            tile[T * T + j * T + i] = c > 0 ? (float) (170.0 * RegionLayout.plateUplift(seed, plates, smp, c, gx, gz)) : 0f;
        }
        synchronized (padTiles) {
            padTiles.put(key, tile);
            while (padTiles.size() > PAD_TILES_KEPT) padTiles.remove(padTiles.keySet().iterator().next());
        }
        return tile;
    }

    /**
     * Land ground base plus what volcanoes add there (base blocks). A caldera
     * floor on low land stops at VOLCANO_FLOOR above the sea: it holds a lake,
     * it does not become sea.
     */
    static double withVolcano(double base, double vol, double flat, double level) {
        return withVolcano(base, vol, flat, level, true);
    }

    /** As withVolcano; clamp false for an impact's flattening (its floor may lie under the sea, Volcanoes.IMPACT). */
    static double withVolcano(double base, double vol, double flat, double level, boolean clamp) {
        if (vol == 0 && flat == 0) return base;
        double v = base + flat * (level - base) + vol;
        // Inside a caldera on what was sea too (flat > 0): its floor is its own, not the
        // coast that ran there before it collapsed (the user, 2026-12-05: "right now we can
        // spot a beach from outside continuing inside the caldera").
        if (!clamp) return v;
        return (base >= 0 || flat > 0) && v < VOLCANO_FLOOR ? VOLCANO_FLOOR : v;
    }

    static final double VOLCANO_FLOOR = 0.5;

    /** Deep-sea node height (cont <= -0.5), final blocks: what Region.borderHeight is in other worlds. */
    float deepHeight(long gi, long gj) {
        return (float) s.limitDepth(floorBase(gi, gj) * s.yScale);
    }

    /** Ground of ring and virtual node (gi, gj), final blocks. Global: depends on no region. */
    public float edgeHeight(long gi, long gj) {
        double c = cont(gi, gj);
        // Volcanoes (Volcanoes.effective: faded out at sea) as RegionGenerator step 4 adds them.
        if (c > 0) {
            double[] o = new double[5];
            volcanoes.sample(null, gi + 0.5, gj + 0.5, o);
            float land = (float) shape(withVolcano(blendedBase(gi, gj), o[0] + o[3], o[1], o[2], o[4] == 0));
            // A pocket's bed (RegionGenerator step 4 alike).
            if (s.inlandSeaLakes && (float) c == (float) POCKET_CONT) {
                double bed = pocketBed(gi, gj);
                if (!Double.isNaN(bed)) land = Math.min(land, (float) s.limitDepth(bed * s.yScale));
            }
            return land;
        }
        double sea;
        if (c <= -0.5) sea = deepHeight(gi, gj);
        else {
            double floor = floorBase(gi, gj);
            double d01 = smoothstep(0.02, 0.5, -c);
            sea = s.limitDepth((-2.5 + (floor + 2.5) * d01) * s.yScale);
        }
        // A caldera's floor over the sea, as on land (RegionGenerator step 4, Volcanoes.Field.applySea).
        double[] o = new double[5];
        volcanoes.sample(null, gi + 0.5, gj + 0.5, o);
        if (o[1] > 0) return (float) s.limitDepth(withVolcano(sea / s.yScale, o[0], o[1], o[2], o[4] == 0) * s.yScale);
        // As the regions' own sea nodes (RegionGenerator step 4: Volcanoes.Field.node, i.e. sample, which shapes a volcano island's cone
        // from its foot); the plain heightAt (effective) left the ring up to 35 blocks under both sides along a border through one (the
        // user, 2026-12-06, seed -7574352630902412022 at -1120 -10710: "region borders are leaving a mark in volcanoes they pass through").
        return (float) (sea + o[0] * s.yScale);
    }

    /** A river entering region (rx, rz) over its border: local node (i, j) and its discharge in node units. */
    public record Inlet(int i, int j, double discharge) {}

    /** Rivers of the continents' drainage that enter region (rx, rz) from a neighbour. */
    public List<Inlet> inlets(int rx, int rz) {
        return gates(rx, rz, true);
    }

    /** Where the continents' drainage leaves region (rx, rz) for a neighbour (discharge as the macro grid has it). */
    public List<Inlet> outlets(int rx, int rz) {
        return gates(rx, rz, false);
    }

    private List<Inlet> gates(int rx, int rz, boolean in) {
        int n = s.regionCells, per = n / Continent.CELL;
        java.util.Set<Continent> seen = new java.util.LinkedHashSet<>();
        long ca0 = (long) rx * per, cb0 = (long) rz * per;
        for (long b = cb0; b < cb0 + per; b++) {
            for (long a = ca0; a < ca0 + per; a++) {
                // Only cells on the region's outer ring can receive a gate.
                if (a != ca0 && a != ca0 + per - 1 && b != cb0 && b != cb0 + per - 1) continue;
                Continent c = continentAt(a, b);
                if (c != null) seen.add(c);
            }
        }
        List<Inlet> out = new ArrayList<>();
        for (Continent c : seen) {
            for (Continent.Gate g : c.gates) {
                // "here" is the gate's cell in this region, "there" the one across the border.
                long ha = in ? g.toA() : g.fromA(), hb = in ? g.toB() : g.fromB();
                long ta = in ? g.fromA() : g.toA(), tb = in ? g.fromB() : g.toB();
                if (Math.floorDiv(ha, per) != rx || Math.floorDiv(hb, per) != rz) continue;
                long tra = Math.floorDiv(ta, per);
                int i, j;
                if (tra != rx) {                                   // across a side facing x
                    i = tra < rx ? 0 : n - 1;
                    j = (int) (hb * Continent.CELL + Continent.CELL / 2 - (long) rz * n);
                } else {
                    j = Math.floorDiv(tb, per) < rz ? 0 : n - 1;
                    i = (int) (ha * Continent.CELL + Continent.CELL / 2 - (long) rx * n);
                }
                out.add(new Inlet(i, j, g.discharge() * Continent.CELL * Continent.CELL));
            }
        }
        return out;
    }
}
