package core.terrain;

import core.util.Png;
import java.util.Locale;

/**
 * Volcano statistics and pictures (Volcanoes; TECTONICS-PLAN.md step 4).
 *
 *   java -cp <classes> core.terrain.VolcanoDiag [seed] [nodes across]
 *
 * Over a square of the plate world centred on (0, 0): volcanic centres by kind
 * and setting, the share active, and the mean distance from a land point to
 * the nearest centre (blocks at xz scale 1; the user asked for about 3000).
 * Writes out/volcanoes_<seed>.png: land and sea, centres coloured by kind
 * (red strato, orange cone field, yellow shield, purple caldera; white ring
 * when active), and out/volcano_shapes_<seed>.png: one of each kind's ground,
 * hill-shaded, at 2 blocks per pixel.
 */
public final class VolcanoDiag {
    public static void main(String[] args) throws Exception {
        long seed = args.length > 0 ? Long.parseLong(args[0]) : 12345;
        int across = args.length > 1 ? Integer.parseInt(args[1]) : 12288;
        Plates p = new Plates(seed, 512);
        Volcanoes vs = new Volcanoes(seed, p);
        long t0 = System.nanoTime();
        java.util.List<Volcanoes.Volcano> all = vs.near(-across / 2.0, -across / 2.0, across / 2.0, across / 2.0);
        double ms = (System.nanoTime() - t0) / 1e6;
        java.util.Map<Long, Volcanoes.Volcano> centres = new java.util.LinkedHashMap<>();
        for (Volcanoes.Volcano v : all) {
            if (Math.abs(v.x) > across / 2.0 || Math.abs(v.z) > across / 2.0) continue;
            centres.putIfAbsent(v.centre, v);
        }
        int[] kinds = new int[5];
        int active = 0;
        for (Volcanoes.Volcano v : centres.values()) {
            kinds[v.kind]++;
            boolean act = false;
            for (Volcanoes.Volcano c : all) if (c.centre == v.centre && c.active) act = true;
            if (act) active++;
        }
        int nc = centres.size();
        System.out.printf(Locale.ROOT, "seed %d, %d x %d nodes (%.0f km): %d centres (%d edifices), %.0f ms%n", seed, across, across, across * 16 / 1000.0, nc, all.size(), ms);
        System.out.printf(Locale.ROOT, "kinds: cone fields %.0f %%, strato %.0f %%, shield %.0f %%, caldera %.0f %%; active %.0f %%%n",
            100.0 * kinds[1] / nc, 100.0 * kinds[2] / nc, 100.0 * kinds[3] / nc, 100.0 * kinds[4] / nc, 100.0 * active / nc);

        // Mean distance from land to the nearest centre, on a grid of points.
        Plates.Sample s = new Plates.Sample();
        double sum = 0, far = 0;
        int land = 0, within1k = 0;
        int step = 48, margin = 1500;
        for (int y = -across / 2 + margin; y < across / 2 - margin; y += step) {
            for (int x = -across / 2 + margin; x < across / 2 - margin; x += step) {
                p.sample(x, y, s);
                if (s.cont <= 0) continue;
                land++;
                double best = Double.MAX_VALUE;
                for (Volcanoes.Volcano v : centres.values()) best = Math.min(best, Math.hypot(v.x - x, v.z - y));
                double b = best * 16;
                sum += b;
                if (b < 1000) within1k++;
                far = Math.max(far, b);
            }
        }
        System.out.printf(Locale.ROOT, "land points %d: mean distance to the nearest centre %.0f blocks; within 1000 blocks %.0f %%; farthest %.0f%n",
            land, sum / land, 100.0 * within1k / land, far);

        // Map.
        int per = 12, w = across / per;
        int[] img = new int[w * w];
        for (int y = 0; y < w; y++) for (int x = 0; x < w; x++) {
            p.sample((x - w / 2) * (double) per, (y - w / 2) * (double) per, s);
            img[y * w + x] = s.cont > 0 ? Png.rgb(0.45, 0.6, 0.35) : Png.rgb(0.1, 0.18, 0.4);
        }
        for (Volcanoes.Volcano v : centres.values()) {
            int px = (int) (v.x / per + w / 2), py = (int) (v.z / per + w / 2);
            int col = switch (v.kind) {
                case Volcanoes.STRATO -> Png.rgb(0.9, 0.1, 0.1);
                case Volcanoes.SHIELD -> Png.rgb(0.95, 0.85, 0.1);
                case Volcanoes.CALDERA -> Png.rgb(0.6, 0.2, 0.8);
                default -> Png.rgb(1.0, 0.5, 0.1);
            };
            boolean act = false;
            for (Volcanoes.Volcano c : all) if (c.centre == v.centre && c.active) act = true;
            for (int dy = -3; dy <= 3; dy++) for (int dx = -3; dx <= 3; dx++) {
                int qx = px + dx, qy = py + dy;
                if (qx < 0 || qy < 0 || qx >= w || qy >= w) continue;
                int d2 = dx * dx + dy * dy;
                if (d2 <= 4) img[qy * w + qx] = col;
                else if (act && d2 <= 10) img[qy * w + qx] = Png.rgb(1, 1, 1);
            }
        }
        new java.io.File("out").mkdirs();
        Png.write("out/volcanoes_" + seed + ".png", w, w, img);

        // One of each kind, side by side: 4 panels of 400 x 400 pixels, 4 blocks per pixel (1600 blocks).
        int pw = 400, bpp = 4;
        int[] sh = new int[4 * pw * pw];
        for (int kind = 1; kind <= 4; kind++) {
            Volcanoes.Volcano pick = null;
            for (Volcanoes.Volcano v : all) if (v.kind == kind && (pick == null || (kind == Volcanoes.CONE_FIELD ? false : v.height > pick.height))) pick = v;
            if (pick == null) continue;
            java.util.List<Volcanoes.Volcano> local = new java.util.ArrayList<>();
            for (Volcanoes.Volcano v : all) if (v.centre == pick.centre) local.add(v);
            double cx = pick.x, cz = pick.z;
            if (kind == Volcanoes.CONE_FIELD) {
                cx = 0; cz = 0;
                for (Volcanoes.Volcano v : local) { cx += v.x / local.size(); cz += v.z / local.size(); }
            }
            float[] hh = new float[pw * pw];
            for (int y = 0; y < pw; y++) for (int x = 0; x < pw; x++) {
                double gx = cx + (x - pw / 2) * bpp / 16.0, gz = cz + (y - pw / 2) * bpp / 16.0;
                hh[y * pw + x] = (float) Volcanoes.heightAt(local, gx, gz);
            }
            for (int y = 0; y < pw; y++) for (int x = 0; x < pw; x++) {
                double h = hh[y * pw + x];
                int col = h < 0 ? Png.rgb(0.2, 0.35, 0.7) : Png.mix(Png.rgb(0.35, 0.55, 0.3), Png.rgb(0.55, 0.45, 0.4), Math.min(1, h / 60.0));
                if (x > 0 && y > 0) col = Png.shade(col, Math.max(0.5, Math.min(1.5, 1.0 + (h - hh[y * pw + x - 1] + h - hh[(y - 1) * pw + x]) / (bpp * 0.8))));
                sh[(y + (kind - 1) / 2 * pw) * (2 * pw) + x + (kind - 1) % 2 * pw] = col;
            }
            System.out.printf(Locale.ROOT, "panel %d: kind %d, height %.0f, radius %.0f blocks, age %.2f%s%n", kind, kind, pick.height, pick.radius * 16, pick.age, pick.active ? ", active" : "");
        }
        Png.write("out/volcano_shapes_" + seed + ".png", 2 * pw, 2 * pw, sh);
    }
}
