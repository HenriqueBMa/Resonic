package core.terrain;

import core.util.Png;
import java.util.Locale;

/**
 * Diagnostic map of the continents' macro terrain (Continent).
 *
 *   java -cp <classes> core.terrain.ContinentDiag [seed] [nodes across]
 *
 * One pixel per coarse cell (Continent.CELL nodes). Writes out/continents_<seed>.png:
 * macro height shaded, trunk rivers in blue by discharge, gates (drainage
 * crossing a region border) magenta, the region grid grey.
 */
public final class ContinentDiag {
    public static void main(String[] args) throws Exception {
        long seed = args.length > 0 ? Long.parseLong(args[0]) : 2026;
        int across = args.length > 1 ? Integer.parseInt(args[1]) : 6144, n = 512;
        int w = across / Continent.CELL, per = n / Continent.CELL;
        long lo = -w / 2;
        Plates p = new Plates(seed, n);
        Plates.Sample s = new Plates.Sample();
        int[] img = new int[w * w];
        boolean[] done = new boolean[w * w];
        float[] hh = new float[w * w];
        java.util.Arrays.fill(hh, -1f);
        double[] q = new double[w * w];
        int conts = 0, gates = 0, biggest = 0;
        double top = 0;
        long t0 = System.nanoTime();
        for (int y = 0; y < w; y++) for (int x = 0; x < w; x++) {
            if (done[y * w + x]) continue;
            long a = lo + x, b = lo + y;
            if (Continent.cellCont(p, a, b, s) <= 0) { done[y * w + x] = true; continue; }
            Continent c = Continent.build(seed, p, a, b, n);
            conts++;
            biggest = Math.max(biggest, c.cells);
            for (int j = 0; j < c.w; j++) for (int i = 0; i < c.w; i++) {
                int k = j * c.w + i;
                if (c.height[k] < 0) continue;
                long ga = c.a0 + i, gb = c.b0 + j;
                int px = (int) (ga - lo), py = (int) (gb - lo);
                if (px < 0 || py < 0 || px >= w || py >= w) continue;
                done[py * w + px] = true;
                hh[py * w + px] = c.height[k];
                q[py * w + px] = c.flow.discharge[k];
                top = Math.max(top, c.height[k]);
            }
            for (Continent.Gate g : c.gates) {
                int px = (int) (g.fromA() - lo), py = (int) (g.fromB() - lo);
                if (px >= 0 && py >= 0 && px < w && py < w) { img[py * w + px] = -1; gates++; }
            }
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        for (int k = 0; k < w * w; k++) {
            int col;
            if (hh[k] < 0) col = Png.rgb(0.1, 0.2, 0.45);
            else {
                double e = Math.min(1, hh[k] / 220.0);
                col = e < 0.5 ? Png.mix(Png.rgb(0.3, 0.55, 0.25), Png.rgb(0.7, 0.65, 0.4), e * 2) : Png.mix(Png.rgb(0.7, 0.65, 0.4), Png.rgb(0.95, 0.95, 0.95), (e - 0.5) * 2);
                // Hill shading from the west.
                int x = k % w;
                if (x > 0 && hh[k - 1] >= 0) col = Png.shade(col, Math.max(0.6, Math.min(1.3, 1.0 + (hh[k] - hh[k - 1]) / 40.0)));
                if (q[k] > 60) col = Png.mix(col, Png.rgb(0.15, 0.35, 0.95), Math.min(1, Math.log(q[k] / 60.0) / 4 + 0.4));
            }
            int x = k % w, y = k / w;
            if (Math.floorMod(x + lo, per) == 0 || Math.floorMod(y + lo, per) == 0) col = Png.mix(col, Png.rgb(0.6, 0.6, 0.6), 0.4);
            if (img[k] == -1) col = Png.rgb(1, 0.1, 0.9);
            img[k] = col;
        }
        new java.io.File("out").mkdirs();
        Png.write("out/continents_" + seed + ".png", w, w, img);
        System.out.printf(Locale.ROOT, "seed %d: %d continents/islands, biggest %d cells (%.0f km wide equal-area), highest macro %.0f base blocks, %d gate cells, %.0f ms%n",
            seed, conts, biggest, Math.sqrt(biggest) * Continent.CELL * 16 / 1000.0, top, gates, ms);
    }
}
