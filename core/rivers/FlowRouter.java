package core.rivers;

/**
 * Flow routing on a coarse height grid: depression filling, flow directions
 * and flow accumulation.
 *
 * ALGORITHM (Priority-Flood + epsilon, Barnes et al. 2014)
 * ---------------------------------------------------------
 * Start from every ocean node that touches land, all at water level 0. Keep a
 * priority queue ordered by water level. Repeatedly take the lowest node c and
 * visit its unvisited neighbours n:
 *
 *     filled[n] = max(height[n], filled[c] + EPS * distance)
 *
 * "The water at n is at least as high as the lowest path to the sea allows."
 * If n lies in a pit, it is raised to just above c, i.e. the pit fills up to
 * its spill point. The tiny EPS tilt makes every filled lake drain towards its
 * outlet, so there are no flat areas with undefined flow direction.
 *
 * Flow direction is then steepest descent on the filled surface (D8: the 8
 * neighbours). Because of the EPS tilt every land node has a strictly lower
 * neighbour, so following receivers always ends in the sea. No cycles, no
 * dead ends. That is the property the whole river system rests on.
 *
 * Complexity O(n log n); about 40 ms for 512 x 512 in Java.
 *
 * Deterministic: ties in the queue are broken by node index.
 */
public final class FlowRouter {
    private FlowRouter() {}

    /** Tilt of filled lake surfaces, blocks per node step. Small enough that a 300-node lake tilts 0.03 blocks. */
    public static final double EPS = 1e-4;

    // 8 neighbours, fixed order (matters for deterministic tie-breaking).
    static final int[] DX = {1, 1, 0, -1, -1, -1, 0, 1};
    static final int[] DZ = {0, 1, 1, 1, 0, -1, -1, -1};
    static final double[] DIST = {1, Math.sqrt(2), 1, Math.sqrt(2), 1, Math.sqrt(2), 1, Math.sqrt(2)};

    /**
     * @param height terrain elevation per node, blocks relative to sea level.
     *               Nodes with height < 0 are ocean. Land nodes on the grid
     *               border are treated as outlets (water leaves the grid
     *               there); region grids never have any, their border is ocean.
     */
    public static FlowField route(int w, int h, float[] height) {
        return route(w, h, height, 0L);
    }

    /** Steepest drop to a neighbour, in blocks per node: at or below FLAT the route wanders most, at or above STEEP least. */
    static final double FLAT_SLOPE = 0.08, STEEP_SLOPE = 0.6;

    /** Weight left to a receiver where the water would turn straight back (see route); 1 at a right angle. */
    static final double OBTUSE_KEEP = 0.25;

    /**
     * @param salt if non-zero, each candidate slope is multiplied by a hashed
     *             factor before the steepest one is chosen; the factor's range
     *             is wide on flat ground and narrow on steep ground. Pure
     *             D8 sends water in exactly 8 directions, so on smooth slopes
     *             rivers (and, through erosion, valleys) come out as long
     *             straight lines. The perturbation makes them wander. Any
     *             strictly lower neighbour is a valid receiver, so all
     *             guarantees are unaffected. Use the same salt for every call
     *             on the same grid so the network is stable between iterations.
     */
    public static FlowField route(int w, int h, float[] height, long salt) {
        return route(w, h, height, salt, null);
    }

    /**
     * @param noOutlet land nodes on the grid border that are NOT outlets (null:
     *                 every one is): rivers entering a plate-world region over
     *                 its border (core.terrain.PlateWorld inlets) flow inwards.
     */
    public static FlowField route(int w, int h, float[] height, long salt, boolean[] noOutlet) {
        return route(w, h, height, salt, noOutlet, Long.MIN_VALUE, 0);
    }

    /**
     * @param ox, oz global index of grid node (0, 0): the perturbation is hashed
     *               from global node indices, so overlapping grids (plate-world
     *               regions and their margins) route alike where they overlap.
     *               ox = Long.MIN_VALUE: hashed from the grid index, as always.
     */
    public static FlowField route(int w, int h, float[] height, long salt, boolean[] noOutlet, long ox, long oz) {
        int n = w * h;
        double[] filled = new double[n];
        boolean[] closed = new boolean[n];
        int[] parent = new int[n];
        int[] order = new int[n];
        int[] rank = new int[n];
        java.util.Arrays.fill(rank, -1);
        java.util.Arrays.fill(parent, -1);
        Heap heap = new Heap(n, filled);

        // Seeds: ocean nodes next to land, and land nodes on the grid border.
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int c = j * w + i;
                if (height[c] < 0) {
                    closed[c] = true;
                    filled[c] = 0;
                    boolean coast = false;
                    for (int k = 0; k < 8 && !coast; k++) {
                        int ni = i + DX[k], nj = j + DZ[k];
                        if (ni >= 0 && nj >= 0 && ni < w && nj < h && height[nj * w + ni] >= 0) coast = true;
                    }
                    if (coast) heap.push(c);
                } else if ((i == 0 || j == 0 || i == w - 1 || j == h - 1) && (noOutlet == null || !noOutlet[c])) {
                    closed[c] = true;
                    filled[c] = height[c];
                    heap.push(c);
                }
            }
        }

        int landCount = 0;
        while (heap.size > 0) {
            int c = heap.pop();
            if (height[c] >= 0) {
                rank[c] = landCount;
                order[landCount++] = c;
            }
            int ci = c % w, cj = c / w;
            for (int k = 0; k < 8; k++) {
                int ni = ci + DX[k], nj = cj + DZ[k];
                if (ni < 0 || nj < 0 || ni >= w || nj >= h) continue;
                int nb = nj * w + ni;
                if (closed[nb]) continue;
                closed[nb] = true;
                filled[nb] = Math.max(height[nb], filled[c] + EPS * DIST[k]);
                parent[nb] = c;
                heap.push(nb);
            }
        }

        // Receivers: steepest descent on the filled surface. Fallback to the
        // flood parent if rounding ever leaves no strictly lower neighbour.
        // Either way the receiver was popped earlier (lower-or-equal level and
        // smaller rank), so the receiver graph is a forest rooted in the sea.
        int[] receiver = new int[n];
        java.util.Arrays.fill(receiver, -1);
        for (int q = 0; q < landCount; q++) {
            int c = order[q];
            int ci = c % w, cj = c / w;
            double best = 0;
            int bestNb = -1;
            long bits = salt == 0 ? 0 : ox == Long.MIN_VALUE ? core.util.Hash.of(salt, c) : core.util.Hash.of(salt, ox + ci, oz + cj);   // 8 bits of randomness per direction
            // How much the choice may wander depends on how flat the ground is:
            // on a steep slope water goes nearly straight down (factor 0.85 ..
            // 1.15), on flat ground almost any lower neighbour will do (0.1 ..
            // 1.9). That is what makes lowland rivers wind and mountain
            // streams run straight.
            double spread = 0;
            if (salt != 0) {
                double steepest = 0;
                for (int k = 0; k < 8; k++) {
                    int ni = ci + DX[k], nj = cj + DZ[k];
                    if (ni < 0 || nj < 0 || ni >= w || nj >= h) continue;
                    double s = (filled[c] - filled[nj * w + ni]) / DIST[k];
                    if (s > steepest) steepest = s;
                }
                double t = (steepest - FLAT_SLOPE) / (STEEP_SLOPE - FLAT_SLOPE);
                t = t < 0 ? 0 : (t > 1 ? 1 : t);
                spread = 0.9 - 0.75 * t * t * (3 - 2 * t);
            }
            for (int k = 0; k < 8; k++) {
                int ni = ci + DX[k], nj = cj + DZ[k];
                if (ni < 0 || nj < 0 || ni >= w || nj >= h) continue;
                int nb = nj * w + ni;
                double slope = (filled[c] - filled[nb]) / DIST[k];
                if (salt != 0) slope *= 1.0 - spread + 2.0 * spread * ((bits >>> (8 * k)) & 255) / 255.0;
                // Joining against the flow (the user, 2026-12-10: "tributaries
                // should be unlikely to join rivers at an obtuse angle"): the
                // neighbour's own receiver is already chosen (it was popped
                // first); if water would turn back more than 90 degrees there,
                // the candidate counts for less, down to OBTUSE_KEEP for a full
                // reversal. Still strictly lower, so every guarantee holds.
                int nr = receiver[nb];
                if (salt != 0 && nr >= 0) {
                    int rdx = nr % w - ni, rdz = nr / w - nj;
                    double cos = (DX[k] * rdx + DZ[k] * rdz) / (DIST[k] * Math.hypot(rdx, rdz));
                    if (cos < 0) slope *= 1.0 + (1.0 - OBTUSE_KEEP) * cos;
                }
                if (slope > best) { best = slope; bestNb = nb; }
            }
            receiver[c] = bestNb >= 0 ? bestNb : parent[c];
        }

        float[] filledF = new float[n];
        for (int c = 0; c < n; c++) filledF[c] = (float) filled[c];
        // Rounding to float must not break monotonicity along receivers.
        for (int q = 0; q < landCount; q++) {
            int c = order[q], r = receiver[c];
            if (r >= 0 && filledF[c] < filledF[r]) filledF[c] = filledF[r];
        }
        return new FlowField(w, h, filledF, receiver, java.util.Arrays.copyOf(order, landCount), rank);
    }

    /**
     * Flow accumulation: discharge[c] = weight[c] + sum of discharge of all
     * nodes that drain into c. One backwards sweep over {@link FlowField#order}.
     *
     * @param weight per-node runoff (e.g. precipitation, about 1 on average), or null for 1 everywhere
     */
    public static void accumulate(FlowField f, float[] weight) {
        f.discharge = accumulated(f, weight);
    }

    /** As accumulate, but returns the totals instead of storing them as the field's discharge. */
    public static float[] accumulated(FlowField f, float[] weight) {
        float[] q = new float[f.w * f.h];
        for (int c : f.order) q[c] = weight == null ? 1f : weight[c];
        for (int k = f.order.length - 1; k >= 0; k--) {
            int c = f.order[k], r = f.receiver[c];
            if (r >= 0 && !f.isOcean(r)) q[r] += q[c];
        }
        return q;
    }

    /**
     * The w x h window of f whose node (0, 0) is f's node (x0, z0): its levels,
     * receivers and discharge as they are in f (a receiver outside the window
     * becomes an off-grid outlet, -1), in f's downstream-first order. For
     * plate-world regions, whose network grid is a window of a routing over
     * the region and its 8 neighbours (core.terrain.RegionGenerator).
     */
    public static FlowField crop(FlowField f, int x0, int z0, int w, int h) {
        int n = w * h;
        float[] filled = new float[n];
        int[] receiver = new int[n], rank = new int[n], order = new int[n];
        float[] discharge = new float[n];
        java.util.Arrays.fill(receiver, -1);
        java.util.Arrays.fill(rank, -1);
        for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
            int c = (z0 + j) * f.w + x0 + i, k = j * w + i;
            filled[k] = f.filled[c];
            if (f.discharge != null) discharge[k] = f.discharge[c];
            int r = f.receiver[c];
            if (r < 0) continue;
            int ri = r % f.w - x0, rj = r / f.w - z0;
            if (ri >= 0 && rj >= 0 && ri < w && rj < h) receiver[k] = rj * w + ri;
        }
        int count = 0;
        byte[] big = new byte[f.w * f.h], parity = new byte[n];
        for (int c : f.order) {
            int r = f.receiver[c];
            big[c] = (r < 0 || f.isOcean(r)) ? 0 : (byte) (1 - big[r]);
            int i = c % f.w - x0, j = c / f.w - z0;
            if (i < 0 || j < 0 || i >= w || j >= h) continue;
            int k = j * w + i;
            rank[k] = count;
            order[count++] = k;
            parity[k] = big[c];
        }
        FlowField out = new FlowField(w, h, filled, receiver, java.util.Arrays.copyOf(order, count), rank);
        out.discharge = discharge;
        out.parity = parity;
        return out;
    }

    /** Binary min-heap of node indices keyed by key[] with index tie-break. */
    private static final class Heap {
        final int[] a;
        final double[] key;
        int size;

        Heap(int cap, double[] key) {
            this.a = new int[cap];
            this.key = key;
        }

        boolean less(int x, int y) {
            return key[x] < key[y] || (key[x] == key[y] && x < y);
        }

        void push(int v) {
            int i = size++;
            while (i > 0) {
                int p = (i - 1) >> 1;
                if (!less(v, a[p])) break;
                a[i] = a[p];
                i = p;
            }
            a[i] = v;
        }

        int pop() {
            int top = a[0];
            int v = a[--size];
            int i = 0;
            while (true) {
                int l = 2 * i + 1;
                if (l >= size) break;
                int r = l + 1;
                int m = (r < size && less(a[r], a[l])) ? r : l;
                if (!less(a[m], v)) break;
                a[i] = a[m];
                i = m;
            }
            a[i] = v;
            return top;
        }
    }
}
