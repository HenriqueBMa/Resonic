package core.terrain;

import core.util.Hash;
import core.util.Png;
import java.util.Locale;

/**
 * Diagnostic map of the plate field (Plates; TECTONICS-PLAN.md step 1).
 *
 *   java -cp build/classes/java/main core.terrain.PlateDiag [seed] [nodes across] [nodes per pixel]
 *
 * Writes out/plates_<seed>.png (land and sea from the plates' continentalness,
 * boundaries red converging / cyan diverging / yellow sliding, thin grey lines
 * on the old region grid for comparison) and out/plates_<seed>_ids.png (each
 * plate its own colour). Prints the land share, the plates, and the continents
 * (connected land) by size.
 */
public final class PlateDiag {
    public static void main(String[] args) throws Exception {
        long seed = args.length > 0 ? Long.parseLong(args[0]) : 2026;
        int across = args.length > 1 ? Integer.parseInt(args[1]) : 6144;
        int per = args.length > 2 ? Integer.parseInt(args[2]) : 6;
        int w = across / per, n = 512;
        Plates p = new Plates(seed, n);
        int[] map = new int[w * w], ids = new int[w * w], forms = new int[w * w];
        boolean[] land = new boolean[w * w];
        Plates.Sample s = new Plates.Sample();
        long t0 = System.nanoTime();
        java.util.Set<Long> plates = new java.util.HashSet<>();
        int[] kinds = new int[3];
        long boundaryPx = 0;
        for (int y = 0; y < w; y++) {
            for (int x = 0; x < w; x++) {
                double gi = (x - w / 2) * (double) per, gj = (y - w / 2) * (double) per;
                p.sample(gi, gj, s);
                plates.add(s.plate);
                int k = y * w + x;
                land[k] = s.cont > 0;
                int col;
                if (s.cont > 0) col = Png.mix(Png.rgb(0.35, 0.6, 0.3), Png.rgb(0.62, 0.55, 0.38), Math.min(1, s.cont));
                else col = Png.mix(Png.rgb(0.45, 0.65, 0.85), Png.rgb(0.08, 0.15, 0.4), Math.min(1, -s.cont / 1.2));
                if (s.boundary < 1.2 * per) {
                    int kind = s.kind();
                    kinds[kind + 1]++;
                    boundaryPx++;
                    int bc = kind == 1 ? Png.rgb(0.9, 0.1, 0.1) : kind == -1 ? Png.rgb(0.1, 0.9, 0.9) : Png.rgb(0.95, 0.85, 0.1);
                    col = Png.mix(col, bc, Math.min(1, 0.4 + 0.6 * Math.hypot(s.conv, s.shear)));
                }
                if (Math.floorMod((long) (gi + n / 2), n) < per || Math.floorMod((long) (gj + n / 2), n) < per) col = Png.mix(col, Png.rgb(0.5, 0.5, 0.5), 0.5);
                map[k] = col;
                long h = Hash.mix(s.plate ^ seed);
                int pc = Png.rgb(0.3 + 0.6 * Hash.unit(h), 0.3 + 0.6 * Hash.unit(Hash.mix(h)), 0.3 + 0.6 * Hash.unit(Hash.mix(h + 1)));
                ids[k] = s.cont > 0 ? Png.shade(pc, 0.7) : pc;
                // Landforms (Boundaries): uplift on land, sea floor (from a plain -55) at sea.
                if (s.cont > 0) {
                    double u = Boundaries.uplift(seed, p, s, s.cont, gi, gj);
                    forms[k] = u < 0.5 ? Png.mix(Png.rgb(0.3, 0.55, 0.25), Png.rgb(0.75, 0.6, 0.35), u / 0.5) : Png.mix(Png.rgb(0.75, 0.6, 0.35), Png.rgb(1, 1, 1), Math.min(1, (u - 0.5) / 0.8));
                } else {
                    double f = Boundaries.seaFloor(seed, p, s, -55, -61);
                    forms[k] = Png.mix(Png.rgb(0.45, 0.7, 0.9), Png.rgb(0.03, 0.05, 0.25), Math.min(1, Math.max(0, (-f - 25) / 36.0)));
                }
            }
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        new java.io.File("out").mkdirs();
        Png.write("out/plates_" + seed + ".png", w, w, map);
        Png.write("out/plates_" + seed + "_ids.png", w, w, ids);
        Png.write("out/plates_" + seed + "_forms.png", w, w, forms);

        // Continents: connected land (4-neighbours), sizes in blocks at xz scale 1.
        int[] comp = new int[w * w];
        java.util.Arrays.fill(comp, -1);
        java.util.List<Integer> sizes = new java.util.ArrayList<>();
        int[] queue = new int[w * w];
        long landPx = 0;
        for (int k0 = 0; k0 < w * w; k0++) {
            if (!land[k0]) continue;
            landPx++;
            if (comp[k0] >= 0) continue;
            int head = 0, tail = 0, id = sizes.size();
            queue[tail++] = k0;
            comp[k0] = id;
            while (head < tail) {
                int c = queue[head++], cx = c % w, cy = c / w;
                int[] nb = {cx > 0 ? c - 1 : -1, cx < w - 1 ? c + 1 : -1, cy > 0 ? c - w : -1, cy < w - 1 ? c + w : -1};
                for (int q : nb) if (q >= 0 && land[q] && comp[q] < 0) { comp[q] = id; queue[tail++] = q; }
            }
            sizes.add(tail);
        }
        sizes.sort(java.util.Collections.reverseOrder());
        double px2 = per * 16.0 * per * 16.0;   // blocks^2 per pixel
        System.out.printf(Locale.ROOT, "seed %d: %d x %d nodes (%.0f km), %d plates seen, %.1f ms per 1000 samples%n",
            seed, across, across, across * 16 / 1000.0, plates.size(), ms / (w * (double) w) * 1000);
        System.out.printf(Locale.ROOT, "land %.1f %% of the map; boundary pixels: converging %.0f %%, diverging %.0f %%, sliding %.0f %%%n",
            100.0 * landPx / (w * w), 100.0 * kinds[2] / boundaryPx, 100.0 * kinds[0] / boundaryPx, 100.0 * kinds[1] / boundaryPx);
        System.out.print("largest landmasses (equal-area width, blocks):");
        for (int q = 0; q < Math.min(12, sizes.size()); q++) System.out.printf(Locale.ROOT, " %.0f", Math.sqrt(sizes.get(q) * px2));
        long small = sizes.stream().filter(v -> v * px2 < 256 * 256).count();
        System.out.printf(Locale.ROOT, "%n%d landmasses, %d of them under 256 x 256 blocks%n", sizes.size(), small);
    }
}
