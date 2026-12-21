package core.terrain;

import core.rivers.ColumnPatch;
import core.rivers.RiverNetwork;
import java.util.HashMap;

/**
 * Diagnostic for "river ends at a lake" / "river disappears" reports.
 *
 *   java -cp out/classes core.terrain.LakeDiag <seed> <blockX> <blockZ> [radiusBlocks]
 *
 * Prints (1) statistics over all lakes of the region containing the position:
 * how many lake nodes are actually wet in the final columns, and which lakes
 * have a wide inflow but no visible outlet; (2) a character map around the
 * position, 4 blocks per character:
 *   ~ river   L lake   o ocean   . dry land   # dry column on a LAKE NODE (the bug)
 *   digits/letters are not used; the centre is marked with @.
 */
public final class LakeDiag {
    private static final HashMap<Long, ColumnPatch> CHUNKS = new HashMap<>();
    private static WorldModel world;

    private static int flagsAt(int x, int z) {
        int cx = x >> 4, cz = z >> 4;
        ColumnPatch p = CHUNKS.computeIfAbsent(((long) cx << 32) ^ (cz & 0xffffffffL), k -> world.chunk(cx, cz));
        int i = ((z & 15) << 4) | (x & 15);
        return (p.hasWater(i) ? 0x100 : 0) | (p.flags[i] & 0xff);
    }

    /**
     * How winding the rivers are. From every river node walk WINDOW nodes
     * downstream; sinuosity = length of that path / straight distance between
     * its ends (1.0 = straight line). Reported separately for flat, medium
     * and steep reaches (drop per block of path). Real meandering lowland
     * rivers are about 1.3 to 2; mountain streams about 1.1.
     */
    static void sinuosity(RiverNetwork net) {
        final int WINDOW = 30;
        double[] sum = new double[3];
        int[] cnt = new int[3];
        for (int c0 = 0; c0 < net.w * net.h; c0++) {
            if (net.halfWidth[c0] <= 0) continue;
            int c = c0;
            double path = 0;
            int steps = 0;
            while (steps < WINDOW) {
                int r = net.flow.receiver[c];
                if (r < 0 || net.flow.isOcean(r)) break;
                path += net.edgeLength(c);                      // along the curved centre line
                c = r;
                steps++;
            }
            if (steps < WINDOW) continue;
            double straight = Math.hypot(net.px[c] - net.px[c0], net.pz[c] - net.pz[c0]);
            if (straight < 1) continue;
            double drop = (net.flow.filled[c0] - net.flow.filled[c]) / path;
            int b = drop < 0.01 ? 0 : drop < 0.05 ? 1 : 2;
            sum[b] += path / straight;
            cnt[b]++;
        }
        System.out.printf(java.util.Locale.ROOT, "sinuosity over %d nodes: flat (drop < 1%%) %.3f [%d reaches], medium %.3f [%d], steep (> 5%%) %.3f [%d]%n",
            WINDOW, sum[0] / Math.max(1, cnt[0]), cnt[0], sum[1] / Math.max(1, cnt[1]), cnt[1], sum[2] / Math.max(1, cnt[2]), cnt[2]);
    }

    /**
     * Lake islands: how many each lake was given, and how many really are
     * islands in the final columns. An island is real if its centre is dry and
     * the dry ground around it (flooded over 4 neighbours) does not reach the
     * edge of a box 1.6 radii + 12 blocks around it, i.e. open water all
     * round; its size is that dry area.
     */
    static void islands(Region r) {
        RiverNetwork net = r.net;
        int lakes = net.lakeLevel.length, planned = 0, real = 0, touching = 0;
        int[] given = new int[8], got = new int[8], tops = new int[6];
        java.util.List<Integer> sizes = new java.util.ArrayList<>();
        StringBuilder where = new StringBuilder();
        for (int id = 0; id < lakes; id++) {
            int k = net.islandFirst[id + 1] - net.islandFirst[id], realHere = 0;
            given[Math.min(7, k)]++;
            int waterY = r.settings.rivers.seaTopY + net.lakeLevel[id];
            for (int q = net.islandFirst[id]; q < net.islandFirst[id + 1]; q++) {
                planned++;
                int o = q * RiverNetwork.ISL_STRIDE;
                int cx = (int) Math.floor(r.originX + net.island[o + RiverNetwork.ISL_X]), cz = (int) Math.floor(r.originZ + net.island[o + RiverNetwork.ISL_Z]);
                double extent = net.island[o + RiverNetwork.ISL_K] * (1 + net.island[o + RiverNetwork.ISL_WARP]);
                int half = (int) Math.ceil(extent * net.island[o + RiverNetwork.ISL_R] + 14), W = 2 * half + 1;
                ColumnPatch p = r.rasterizer.rasterize(cx - half, cz - half, W, W);
                int c0 = half * W + half;
                if (p.hasWater(c0)) continue;
                boolean[] seen = new boolean[W * W];
                int[] queue = new int[W * W];
                int head = 0, tail = 0;
                boolean edge = false;
                queue[tail++] = c0;
                seen[c0] = true;
                while (head < tail) {
                    int c = queue[head++], x = c % W, z = c / W;
                    if (x == 0 || z == 0 || x == W - 1 || z == W - 1) { edge = true; break; }
                    for (int d = 0; d < 4; d++) {
                        int nb = (z + (d == 2 ? 1 : d == 3 ? -1 : 0)) * W + x + (d == 0 ? 1 : d == 1 ? -1 : 0);
                        if (seen[nb] || p.hasWater(nb)) continue;
                        seen[nb] = true;
                        queue[tail++] = nb;
                    }
                }
                if (edge) { touching++; continue; }
                real++;
                realHere++;
                sizes.add(tail);
                int top = 0;
                for (int i = 0; i < tail; i++) top = Math.max(top, p.groundY[queue[i]] - waterY);
                tops[Math.min(5, top)]++;
                if (where.length() < 240) where.append(" ").append(cx).append(",").append(cz).append("(").append(tail).append("/").append(top).append(")");
            }
            got[Math.min(7, realHere)]++;
        }
        StringBuilder g = new StringBuilder(), h = new StringBuilder();
        for (int k = 0; k < 8; k++) {
            g.append(String.format(java.util.Locale.ROOT, " %d:%.0f%%", k, 100.0 * given[k] / Math.max(1, lakes)));
            h.append(String.format(java.util.Locale.ROOT, " %d:%.0f%%", k, 100.0 * got[k] / Math.max(1, lakes)));
        }
        System.out.printf("islands: %d lakes; islands given per lake%s%n", lakes, g);
        System.out.printf("  real islands per lake%s; %d of %d real, %d touch a shore, %d stayed under water%n", h, real, planned, touching, planned - real - touching);
        if (!sizes.isEmpty()) {
            java.util.Collections.sort(sizes);
            long sum = 0;
            for (int s : sizes) sum += s;
            System.out.printf("  dry area (columns): mean %d, median %d, 90th percentile %d, largest %d%n",
                sum / sizes.size(), sizes.get(sizes.size() / 2), sizes.get((int) (sizes.size() * 0.9)), sizes.get(sizes.size() - 1));
            System.out.printf("  highest ground above the water: 0-1 blocks %d, 2 %d, 3 %d, 4 %d, 5+ %d islands%n",
                tops[0] + tops[1], tops[2], tops[3], tops[4], tops[5]);
        }
        if (where.length() > 0) System.out.println("  e.g. at (dry columns / height)" + where);
    }

    /**
     * How fast lakes on rivers deepen from their shores: for the first
     * maxLakes lakes of the region, the average water depth (blocks) of lake
     * columns at 4-neighbour distance d from the nearest dry column, and the
     * share of first columns (d = 1) that are already 3 or more deep.
     */
    static void shores(Region r, int maxLakes) {
        RiverNetwork net = r.net;
        int n = r.n, lakes = Math.min(net.lakeLevel.length, maxLakes);
        double[] sum = new double[16];
        long[] cnt = new long[16];
        long deepFirst = 0;
        for (int id = 0; id < lakes; id++) {
            int i0 = n, i1 = -1, j0 = n, j1 = -1;
            for (int c = 0; c < n * n; c++) {
                if (net.lakeId[c] != id) continue;
                i0 = Math.min(i0, c % n); i1 = Math.max(i1, c % n); j0 = Math.min(j0, c / n); j1 = Math.max(j1, c / n);
            }
            int x0 = (int) Math.floor(r.originX + (i0 - 1) * r.cell), z0 = (int) Math.floor(r.originZ + (j0 - 1) * r.cell);
            int x1 = (int) Math.ceil(r.originX + (i1 + 2) * r.cell), z1 = (int) Math.ceil(r.originZ + (j1 + 2) * r.cell);
            ColumnPatch p = r.rasterizer.rasterize(x0, z0, x1 - x0, z1 - z0);
            int W = p.w, H = p.h;
            int[] dist = new int[W * H], queue = new int[W * H];
            int head = 0, tail = 0;
            for (int c = 0; c < W * H; c++) {
                dist[c] = p.hasWater(c) ? -1 : 0;
                if (dist[c] == 0) queue[tail++] = c;
            }
            while (head < tail) {
                int c = queue[head++], x = c % W, z = c / W;
                for (int k = 0; k < 4; k++) {
                    int nx = x + (k == 0 ? 1 : k == 1 ? -1 : 0), nz = z + (k == 2 ? 1 : k == 3 ? -1 : 0);
                    if (nx < 0 || nz < 0 || nx >= W || nz >= H) continue;
                    int nb = nz * W + nx;
                    if (dist[nb] >= 0) continue;
                    dist[nb] = dist[c] + 1;
                    queue[tail++] = nb;
                }
            }
            for (int c = 0; c < W * H; c++) {
                int d = dist[c];
                if (d < 1 || d > 15 || (p.flags[c] & ColumnPatch.LAKE) == 0 || (p.flags[c] & (ColumnPatch.POND | ColumnPatch.RIVER)) != 0) continue;
                int depth = p.waterY[c] - p.groundY[c];
                sum[d] += depth;
                cnt[d]++;
                if (d == 1 && depth >= 3) deepFirst++;
            }
        }
        StringBuilder sb = new StringBuilder("shores of " + lakes + " lakes, mean depth at 1..15 blocks from the shore:");
        for (int d = 1; d <= 15; d++) sb.append(String.format(java.util.Locale.ROOT, " %.1f", sum[d] / Math.max(1, cnt[d])));
        System.out.println(sb);
        System.out.printf(java.util.Locale.ROOT, "  first water columns 3+ deep: %.0f %% of %d%n", 100.0 * deepFirst / Math.max(1, cnt[1]), cnt[1]);
    }

    public static void main(String[] args) {
        long seed = Long.parseLong(args[0]);
        int bx = Integer.parseInt(args[1]), bz = Integer.parseInt(args[2]);
        int radius = args.length > 3 ? Integer.parseInt(args[3]) : 240;
        WorldSettings s = new WorldSettings();
        if (args.length > 4) s.xzScale = Double.parseDouble(args[4]);
        if (args.length > 5) {
            s.yScale = Double.parseDouble(args[5]);
            s.maxY = (int) Math.ceil((63 + 257 * s.yScale) / 16.0) * 16;
            s.minY = -64;                                             // as every Resonic height tier
        }
        s.freeze();
        world = new WorldModel(seed, s);
        Region r = world.regionAt(bx, bz);
        RiverNetwork net = r.net;
        int n = r.n;

        // ---- 1. per-lake statistics -------------------------------------------
        int lakes = net.lakeLevel.length;
        int[] nodes = new int[lakes], wetNodes = new int[lakes];
        float[] inflow = new float[lakes], outflow = new float[lakes];
        for (int c = 0; c < n * n; c++) {
            int id = net.lakeId[c];
            int rc = net.flow.receiver[c];
            if (id >= 0) {
                nodes[id]++;
                int x = (int) Math.floor(r.originX + (c % n + 0.5) * r.cell), z = (int) Math.floor(r.originZ + (c / n + 0.5) * r.cell);
                int f = flagsAt(x, z);
                if ((f & 0x100) != 0) wetNodes[id]++;
                if (rc >= 0 && net.lakeId[rc] != id) outflow[id] = Math.max(outflow[id], net.halfWidth[c]);
            } else if (rc >= 0 && net.lakeId[rc] >= 0) {
                inflow[net.lakeId[rc]] = Math.max(inflow[net.lakeId[rc]], net.halfWidth[c]);
            }
        }
        int totalNodes = 0, totalWet = 0, fullyDry = 0, noOutlet = 0, bigInSmallLake = 0;
        for (int id = 0; id < lakes; id++) {
            totalNodes += nodes[id];
            totalWet += wetNodes[id];
            if (wetNodes[id] == 0) fullyDry++;
            if (outflow[id] <= 0) noOutlet++;
            if (inflow[id] >= 4 && nodes[id] <= 12) bigInSmallLake++;
        }
        System.out.printf("lakes: %d, lake nodes: %d, of which wet at the node centre: %d (%.0f%%)%n",
            lakes, totalNodes, totalWet, 100.0 * totalWet / Math.max(1, totalNodes));
        System.out.printf("lakes with NO wet node centre: %d; lakes whose outlet node has no river width: %d; "
            + "lakes of <= 12 nodes fed by a river >= 8 blocks wide: %d%n", fullyDry, noOutlet, bigInSmallLake);

        sinuosity(net);
        islands(r);
        shores(r, Integer.getInteger("shoreLakes", 12));

        // ---- 2. lakes near the position ---------------------------------------
        double u0 = r.toU(bx), v0 = r.toV(bz);
        boolean[] near = new boolean[lakes];
        int rad = (int) Math.ceil(radius / r.cell);
        for (int j = (int) v0 - rad; j <= (int) v0 + rad; j++)
            for (int i = (int) u0 - rad; i <= (int) u0 + rad; i++)
                if (i >= 0 && j >= 0 && i < n && j < n && net.lakeId[j * n + i] >= 0) near[net.lakeId[j * n + i]] = true;
        for (int id = 0; id < lakes; id++) {
            if (near[id]) System.out.printf("  lake %d: level %d, %d nodes, %d wet, widest inflow %.1f, outlet width %.1f (half widths, blocks)%n",
                id, net.lakeLevel[id], nodes[id], wetNodes[id], inflow[id], outflow[id]);
        }

        // ---- 3. map -------------------------------------------------------------
        int step = 4;
        for (int z = bz - radius; z <= bz + radius; z += step) {
            StringBuilder sb = new StringBuilder();
            for (int x = bx - radius; x <= bx + radius; x += step) {
                int f = flagsAt(x, z);
                int i = (int) Math.floor(r.toU(x) + 0.5), j = (int) Math.floor(r.toV(z) + 0.5);
                boolean lakeNode = i >= 0 && j >= 0 && i < n && j < n && net.lakeId[j * n + i] >= 0;
                char ch;
                if (Math.abs(x - bx) < step / 2 + 1 && Math.abs(z - bz) < step / 2 + 1) ch = '@';
                else if ((f & ColumnPatch.OCEAN) != 0) ch = 'o';
                else if ((f & ColumnPatch.LAKE) != 0 && (f & 0x100) != 0) ch = 'L';
                else if ((f & 0x100) != 0) ch = '~';
                else ch = lakeNode ? '#' : '.';
                sb.append(ch);
            }
            System.out.println(sb);
        }
    }
}
