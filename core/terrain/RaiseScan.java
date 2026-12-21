package core.terrain;

import core.rivers.ColumnPatch;
import core.rivers.RiverNetwork;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Diagnostic: scans the rivers of region (0, 0) for terrain RAISED above its
 * natural height by river rules (levees, banks). Rasterizes a 48 x 48 window
 * around every 4th river vertex.
 *
 *   java -cp out/classes core.terrain.RaiseScan <seed> [xzScale] [yScale]
 *
 * Prints a histogram of raised dry columns and the worst places, with the
 * river's drop per block there (steep rivers are the suspects).
 */
public final class RaiseScan {
    public static void main(String[] args) {
        long seed = Long.parseLong(args[0]);
        WorldSettings s = new WorldSettings();
        if (args.length > 1) s.xzScale = Double.parseDouble(args[1]);
        if (args.length > 2) {
            s.yScale = Double.parseDouble(args[2]);
            s.maxY = (int) Math.ceil((63 + 257 * s.yScale) / 16.0) * 16;
            s.minY = -64;                                             // as every Resonic height tier
        }
        s.freeze();
        Region r = new WorldModel(seed, s).region(0, 0);
        RiverNetwork net = r.net;
        int win = 48;
        int[] raised = new int[win * win];
        long[] hist = new long[10];
        long dryNear = 0;
        record Spot(int x, int z, int raise, double drop, int width) {}
        ArrayList<Spot> worst = new ArrayList<>();
        int windows = 0;
        ArrayList<String> ones = new ArrayList<>();
        long[] cut = new long[64];
        double[] ts = new double[3];
        for (int c = 0; c < net.w * net.h; c += 4) {
            if (net.halfWidth[c] <= 0) continue;
            int rc = net.flow.receiver[c];
            if (rc < 0) continue;
            int vx = (int) Math.floor(r.originX + net.px[c]), vz = (int) Math.floor(r.originZ + net.pz[c]);
            int x0 = vx - win / 2, z0 = vz - win / 2;
            ColumnPatch p = r.rasterizer.rasterize(x0, z0, win, win, raised);
            windows++;
            int mx = 0, mi = -1;
            for (int i = 0; i < win * win; i++) {
                if (p.hasWater(i) && (p.flags[i] & core.rivers.ColumnPatch.RIVER) != 0 && (p.flags[i] & (core.rivers.ColumnPatch.LAKE | core.rivers.ColumnPatch.OCEAN)) == 0) {
                    r.sampler.sample(x0 + i % win + 0.5, z0 + i / win + 0.5, ts);
                    int below = (int) Math.floor(ts[0]) - (p.poolY[i] - s.rivers.seaTopY);
                    cut[Math.max(0, Math.min(cut.length - 1, below))]++;
                }
                if (!p.hasWater(i) && p.waterDist[i] < 24) dryNear++;
                hist[Math.min(9, raised[i])]++;
                if (raised[i] > mx) { mx = raised[i]; mi = i; }
            }
            if (mx == 1 && ones.size() < 6 && (windows % 97) == 0) ones.add((x0 + mi % win) + " " + (z0 + mi / win));
            if (mx >= 2) {
                double len = Math.hypot(net.px[rc] - net.px[c], net.pz[rc] - net.pz[c]);
                double drop = (net.flow.filled[c] - (net.flow.isOcean(rc) ? 0 : net.flow.filled[rc])) / Math.max(1, len);
                worst.add(new Spot(x0 + mi % win, z0 + mi / win, mx, drop, (int) (2 * net.halfWidth[c])));
            }
        }
        System.out.printf(Locale.ROOT, "%d windows; dry columns within 24 blocks of water: %d%n", windows, dryNear);
        StringBuilder sb = new StringBuilder("raised by 1..9+ blocks:");
        for (int k = 1; k < 10; k++) sb.append(' ').append(hist[k]);
        System.out.println(sb);
        System.out.println("some places raised by 1: " + ones);
        // How far river water lies below the natural (uncarved) ground at its own column.
        long tot = 0, sum = 0;
        for (int k = 0; k < cut.length; k++) { tot += cut[k]; sum += (long) k * cut[k]; }
        long acc = 0;
        int p50 = 0, p90 = 0, p99 = 0, maxCut = 0;
        for (int k = 0; k < cut.length; k++) {
            acc += cut[k];
            if (p50 == 0 && acc >= tot * 0.5) p50 = k;
            if (p90 == 0 && acc >= tot * 0.9) p90 = k;
            if (p99 == 0 && acc >= tot * 0.99) p99 = k;
            if (cut[k] > 0) maxCut = k;
        }
        System.out.printf(Locale.ROOT, "river water below natural ground (blocks): mean %.1f, median %d, 90%% %d, 99%% %d, max %d%s%n",
            sum / (double) Math.max(1, tot), p50, p90, p99, maxCut, maxCut == cut.length - 1 ? "+" : "");
        worst.sort((a, b) -> b.raise() != a.raise() ? b.raise() - a.raise() : Double.compare(b.drop(), a.drop()));
        System.out.println("worst places (x z: raise, river drop per block, width):");
        for (int k = 0; k < Math.min(12, worst.size()); k++) {
            Spot w = worst.get(k);
            System.out.printf(Locale.ROOT, "  %d %d: +%d, drop %.3f, width %d%n", w.x(), w.z(), w.raise(), w.drop(), w.width());
        }
        // How raise relates to steepness.
        double[] lim = {0.01, 0.03, 0.06, 0.1, 1e9};
        int[] n = new int[lim.length], nr = new int[lim.length];
        for (int c = 0; c < net.w * net.h; c += 4) {
            if (net.halfWidth[c] <= 0) continue;
            int rc = net.flow.receiver[c];
            if (rc < 0) continue;
            double len = Math.hypot(net.px[rc] - net.px[c], net.pz[rc] - net.pz[c]);
            double drop = (net.flow.filled[c] - (net.flow.isOcean(rc) ? 0 : net.flow.filled[rc])) / Math.max(1, len);
            int b = 0;
            while (drop >= lim[b]) b++;
            n[b]++;
        }
        for (Spot w : worst) { int b = 0; while (w.drop() >= lim[b]) b++; nr[b]++; }
        System.out.println("river vertices by drop per block (<1%, <3%, <6%, <10%, more): sampled " + java.util.Arrays.toString(n)
            + ", with a raise of 2+ blocks nearby " + java.util.Arrays.toString(nr));
    }
}
