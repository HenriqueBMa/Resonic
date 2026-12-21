package core.terrain;

import core.rivers.RiverNetwork;
import java.util.Locale;

/**
 * Diagnostic: the river edges passing near a block position, with their
 * levels, step schedule and the natural ground beside them.
 *
 *   java -cp out/classes core.terrain.EdgeDiag <seed> <x> <z> [yScale [xzScale]]
 */
public final class EdgeDiag {
    public static void main(String[] args) {
        long seed = Long.parseLong(args[0]);
        int x = Integer.parseInt(args[1]), z = Integer.parseInt(args[2]);
        WorldSettings s = new WorldSettings();
        if (args.length > 4) s.xzScale = Double.parseDouble(args[4]);
        if (args.length > 3) {
            s.yScale = Double.parseDouble(args[3]);
            s.maxY = (int) Math.ceil((63 + 257 * s.yScale) / 16.0) * 16;
            s.minY = -64;                                             // as every Resonic height tier
        }
        s.freeze();
        Region r = new WorldModel(seed, s).regionAt(x, z);
        RiverNetwork net = r.net;
        double lx = x + 0.5 - r.originX, lz = z + 0.5 - r.originZ;
        RiverNetwork.Edge e = new RiverNetwork.Edge();
        double[] ts = new double[3];
        for (int a = 0; a < net.w * net.h; a++) {
            if (!net.hasEdge(a)) continue;
            net.edge(a, e);
            double d = e.project(lx, lz), t = e.projT;
            if (d > 12) continue;
            System.out.printf(Locale.ROOT, "edge %d -> %d: length %.1f along its curve, half widths %.1f..%.1f, levels %d -> %d, %d steps; column at t %.2f, %.1f from centre line%n",
                a, e.b, e.arcLen, e.wa, e.wb, e.la, e.lb, e.lips, t, d);
            StringBuilder sb = new StringBuilder("   steps (t: level):");
            for (int k = 0; k < e.lips; k++) sb.append(String.format(Locale.ROOT, " %.2f:%d", e.stepT(k), e.stepLevel(k)));
            System.out.println(sb);
            int lvl = e.levelAt(lx, lz);
            System.out.printf("   column: still level %d, surface %d, flow %d%n", lvl, e.lastTop, e.lastFlow);
            // natural ground beside the edge every 2 blocks, along its curve
            double len = e.arcLen;
            double[] pt = new double[4];
            StringBuilder g = new StringBuilder("   bank ground (min of both sides, every 2 blocks from A):");
            for (double dist = 0; dist <= len; dist += 2) {
                double tt = dist / len, hw = e.wa + (e.wb - e.wa) * tt + 0.5;
                net.curvePoint(a, tt, pt);
                double cx = pt[0], cz = pt[1], nx = -pt[3], nz = pt[2];
                r.sampler.sample(r.originX + cx + nx * hw, r.originZ + cz + nz * hw, ts);
                double b1 = ts[0];
                r.sampler.sample(r.originX + cx - nx * hw, r.originZ + cz - nz * hw, ts);
                g.append(String.format(Locale.ROOT, " %.1f", Math.min(b1, ts[0]) / 1.0));
            }
            System.out.println(g);
        }
        r.sampler.sample(x + 0.5, z + 0.5, ts);
        System.out.printf(Locale.ROOT, "natural ground at the column (base, relative to sea): %.2f%n", ts[0]);
    }
}
