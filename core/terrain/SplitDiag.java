package core.terrain;

import core.rivers.ColumnPatch;
import core.rivers.RiverNetwork;
import java.util.Locale;

/**
 * Diagnostic: rivers that split around an island (RiverNetwork.computeSplits)
 * and oxbow lakes (RiverNetwork.computeOxbows) in the regions around (0, 0):
 * what was tried and which test failed, some of each with their widths, and
 * around every one the water checks: rocks (SealPass I3 fixes), dry columns
 * raised above their natural ground, water beside lower dry ground, and
 * chunk-by-chunk against one big patch.
 *
 *   java -cp out/classes core.terrain.SplitDiag <seed> [xzScale [yScale [radius [count]]]]
 *
 * radius 1 = the 3 x 3 regions around the origin (default 0: region 0, 0);
 * "count" skips the water checks.
 */
public final class SplitDiag {
    private static final String[] NAMES = {"tried", "too short", "original banks", "sea", "lake", "island", "banks",
        "floodplain rise", "other rivers", "other side channels", "folds", "steps near the ends", "made"};
    private static final String[] OX_NAMES = {"tried", "too steep", "sea", "lake", "banks", "floodplain rise", "rivers",
        "side channels", "made"};

    public static void main(String[] args) {
        long seed = Long.parseLong(args[0]);
        WorldSettings s = new WorldSettings();
        if (args.length > 1) s.xzScale = Double.parseDouble(args[1]);
        if (args.length > 2) {
            s.yScale = Double.parseDouble(args[2]);
            s.maxY = (int) Math.ceil((63 + 257 * s.yScale) / 16.0) * 16;
            s.minY = -64;                                             // as every Resonic height tier
        }
        int radius = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        boolean countOnly = args.length > 4 && args[4].equals("count");   // no water checks (fast)
        s.freeze();
        WorldModel m = new WorldModel(seed, s);
        int[] sum = new int[3 * RiverNetwork.SPLIT_STATS], oxSum = new int[RiverNetwork.OXBOW_STATS];
        int splits = 0, oxbows = 0, shown = 0, oxShown = 0, rocks = 0, raisedCols = 0, leaks = 0, seams = 0;
        int[] oxProblems = new int[4];                                // rocks, raised, leaks, seams in the boxes round oxbow lakes
        int[] byLevel = new int[4];                                   // water 0-3, 4-15, 16-63, 64+ blocks above sea level
        java.util.List<String> problems = new java.util.ArrayList<>(), oxList = new java.util.ArrayList<>();
        double widest = 0, longest = 0;
        for (int rz = -radius; rz <= radius; rz++) {
            for (int rx = -radius; rx <= radius; rx++) {
                Region r = m.region(rx, rz);
                RiverNetwork net = r.net;
                int[] st = net.splitStats();
                for (int i = 0; i < st.length; i++) sum[i] += st[i];
                int[] ox = net.oxbowStats();
                for (int i = 0; i < ox.length; i++) oxSum[i] += ox[i];
                RiverNetwork.Edge e = new RiverNetwork.Edge();
                for (int q = 0; q < net.sidePieces(); q++) {
                    int ch = net.sideChannelOf(q);
                    if (q > 0 && net.sideChannelOf(q - 1) == ch) continue;   // one check per channel
                    net.sideEdge(q, e);
                    boolean oxbow = net.oxbowPiece(q);
                    // The channel's points (all its pieces) and length.
                    double minX = Double.MAX_VALUE, minZ = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
                    double length = 0, hwMax = 0;
                    for (int q2 = q; q2 < net.sidePieces() && net.sideChannelOf(q2) == ch; q2++) {
                        RiverNetwork.Edge e2 = new RiverNetwork.Edge();
                        net.sideEdge(q2, e2);
                        length += e2.arcLen;
                        hwMax = Math.max(hwMax, net.sideHalfWidth(q2));
                        double[] pts = net.sidePiecePoints(q2);
                        for (int k = 0; k < pts.length; k += 2) {
                            minX = Math.min(minX, pts[k]); maxX = Math.max(maxX, pts[k]);
                            minZ = Math.min(minZ, pts[k + 1]); maxZ = Math.max(maxZ, pts[k + 1]);
                        }
                    }
                    double ax = r.originX + net.px[e.a], az = r.originZ + net.pz[e.a];
                    double bx = r.originX + net.px[e.b], bz = r.originZ + net.pz[e.b];
                    String what;
                    if (oxbow) {
                        oxbows++;
                        what = String.format(Locale.ROOT, "oxbow at %d %d", (int) (r.originX + 0.5 * (minX + maxX)), (int) (r.originZ + 0.5 * (minZ + maxZ)));
                        if (oxShown++ < 8) {
                            System.out.printf(Locale.ROOT, "  oxbow at %d %d (water y %d): river %.1f wide, lake %.1f wide, %.0f blocks long, %.0f x %.0f%n",
                                (int) (r.originX + 0.5 * (minX + maxX)), (int) (r.originZ + 0.5 * (minZ + maxZ)), s.rivers.seaTopY + e.la,
                                2 * net.halfWidth[e.a], 2 * hwMax, length, maxX - minX, maxZ - minZ);
                        }
                    } else {
                        splits++;
                        what = String.format(Locale.ROOT, "split %d %d -> %d %d", (int) ax, (int) az, (int) bx, (int) bz);
                        byLevel[e.la < 4 ? 0 : e.la < 16 ? 1 : e.la < 64 ? 2 : 3]++;
                        widest = Math.max(widest, 2 * net.halfWidth[e.a]);
                        longest = Math.max(longest, length);
                        if (shown++ < 8) {
                            System.out.printf(Locale.ROOT, "  %d %d -> %d %d (water y %d): river %.1f wide, original channel %.1f, side channel %.1f%n",
                                (int) ax, (int) az, (int) bx, (int) bz, s.rivers.seaTopY + e.la,
                                2 * net.halfWidth[e.a], 2 * net.edgeHalfWidth(e.a), 2 * e.wa);
                        }
                        minX = Math.min(minX, Math.min(net.px[e.a], net.px[e.b])); maxX = Math.max(maxX, Math.max(net.px[e.a], net.px[e.b]));
                        minZ = Math.min(minZ, Math.min(net.pz[e.a], net.pz[e.b])); maxZ = Math.max(maxZ, Math.max(net.pz[e.a], net.pz[e.b]));
                    }
                    if (countOnly) continue;
                    // A chunk-aligned box around the channel, 64 blocks of margin.
                    int x0 = Math.floorDiv((int) Math.floor(r.originX + minX) - 64, 16) * 16;
                    int z0 = Math.floorDiv((int) Math.floor(r.originZ + minZ) - 64, 16) * 16;
                    int w = ((int) Math.ceil(r.originX + maxX) + 64 - x0 + 15) / 16 * 16;
                    int h = ((int) Math.ceil(r.originZ + maxZ) + 64 - z0 + 15) / 16 * 16;
                    int[] raised = new int[w * h];
                    ColumnPatch p = r.rasterizer.rasterize(x0, z0, w, h, raised);
                    for (int i = 0; i < w * h; i++) {
                        boolean rock = (p.flags[i] & ColumnPatch.ROCK) != 0;
                        if (rock) { rocks++; if (oxbow) oxProblems[0]++; }
                        if (raised[i] > 0) { raisedCols++; if (oxbow) oxProblems[1]++; }
                        if ((rock || raised[i] > 0) && (oxbow ? oxList.size() < 8 : problems.size() < 8)) {
                            double lx = x0 + i % w + 0.5 - r.originX, lz = z0 + i / w + 0.5 - r.originZ, near = Double.MAX_VALUE;
                            for (int q2 = 0; q2 < net.sidePieces(); q2++) near = Math.min(near, net.sideCentreLineDistance(q2, lx, lz) - net.sideHalfWidth(q2));
                            (oxbow ? oxList : problems).add(String.format(Locale.ROOT, "%s at %d %d, %.1f blocks from a side channel's water (%s)",
                                rock ? "rock" : "raised +" + raised[i], x0 + i % w, z0 + i / w, near, what));
                        }
                    }
                    for (int z = 1; z < h - 1; z++) {
                        for (int x = 1; x < w - 1; x++) {
                            int i = z * w + x;
                            if (p.waterY[i] == ColumnPatch.NO_WATER) continue;
                            for (int n : new int[] {i - 1, i + 1, i - w, i + w}) {
                                if (p.waterY[n] == ColumnPatch.NO_WATER && p.groundY[n] < p.poolY[i]) { leaks++; if (oxbow) oxProblems[2]++; break; }
                            }
                        }
                    }
                    for (int cz = 0; cz < h; cz += 16) {
                        for (int cx = 0; cx < w; cx += 16) {
                            ColumnPatch c = r.rasterizer.rasterize(x0 + cx, z0 + cz, 16, 16);
                            for (int z = 0; z < 16; z++) {
                                for (int x = 0; x < 16; x++) {
                                    int i = (cz + z) * w + cx + x, j = z * 16 + x;
                                    if (c.groundY[j] != p.groundY[i] || c.waterY[j] != p.waterY[i]
                                        || c.poolY[j] != p.poolY[i] || c.flags[j] != p.flags[i]) { seams++; if (oxbow) oxProblems[3]++; }
                                }
                            }
                        }
                    }
                }
            }
        }
        for (int row = 0; row < 3; row++) {
            StringBuilder sb = new StringBuilder(row == 0 ? "water 0-3 above the sea: " : row == 1 ? "higher water: " : "rivers 12+ wide: ");
            for (int i = 0; i < NAMES.length; i++) sb.append(NAMES[i]).append(' ').append(sum[row * RiverNetwork.SPLIT_STATS + i]).append(i + 1 < NAMES.length ? ", " : "");
            System.out.println(sb);
        }
        StringBuilder sb = new StringBuilder("oxbow lakes: ");
        for (int i = 0; i < OX_NAMES.length; i++) sb.append(OX_NAMES[i]).append(' ').append(oxSum[i]).append(i + 1 < OX_NAMES.length ? ", " : "");
        System.out.println(sb);
        System.out.printf(Locale.ROOT, "water 0-3 / 4-15 / 16-63 / 64+ blocks above sea level: %d / %d / %d / %d; widest river split %.1f, longest side channel %.0f blocks%n",
            byLevel[0], byLevel[1], byLevel[2], byLevel[3], widest, longest);
        System.out.printf(Locale.ROOT, "%d splits and %d oxbow lakes checked (%.2f oxbows per split): rocks %d, raised dry columns %d, water beside lower dry ground %d, chunk seams %d%n",
            splits, oxbows, splits > 0 ? (double) oxbows / splits : 0, rocks, raisedCols, leaks, seams);
        System.out.printf(Locale.ROOT, "  of those in the boxes round oxbow lakes: rocks %d, raised %d, water beside lower dry ground %d, chunk seams %d%n",
            oxProblems[0], oxProblems[1], oxProblems[2], oxProblems[3]);
        for (String pr : problems) System.out.println("  " + pr);
        for (String pr : oxList) System.out.println("  " + pr);
    }
}
