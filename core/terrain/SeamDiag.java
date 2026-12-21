package core.terrain;

import core.util.Png;
import java.util.Locale;

/**
 * Plate worlds (WorldSettings.plateContinents): do neighbouring regions meet?
 *
 *   java -cp <classes> core.terrain.SeamDiag [seed] [rx0] [rz0]
 *
 * Builds the 2 x 2 regions from (rx0, rz0), then along each shared border
 * compares the ground each side draws at the border itself (Region.smoothHeight
 * a hair inside each), and the step across it against the typical step between
 * neighbouring columns. Writes out/seam_<seed>.png: the four regions' node
 * heights, hill-shaded, rivers blue, borders marked by small ticks only.
 */
public final class SeamDiag {
    public static void main(String[] args) throws Exception {
        long seed = args.length > 0 ? Long.parseLong(args[0]) : 12345;
        int rx0 = args.length > 1 ? Integer.parseInt(args[1]) : 0, rz0 = args.length > 2 ? Integer.parseInt(args[2]) : 0;
        WorldSettings s = new WorldSettings();
        s.plateContinents = true;
        s.deepOceans = true;
        s.freeze();
        WorldModel w = new WorldModel(seed, s);
        Region[][] r = new Region[2][2];
        for (int b = 0; b < 2; b++) for (int a = 0; a < 2; a++) {
            long t0 = System.nanoTime();
            r[b][a] = w.region(rx0 + a, rz0 + b);
            System.out.printf(Locale.ROOT, "region %d %d: %.0f ms%n", rx0 + a, rz0 + b, (System.nanoTime() - t0) / 1e6);
        }
        int n = s.regionCells;
        double cell = s.cellSize();
        // Vertical border between (0, b) and (1, b); horizontal between (a, 0) and (a, 1).
        for (int pass = 0; pass < 2; pass++) {
            double worst = 0, sumStep = 0, sumIn = 0, landPts = 0, pts = 0;
            for (int q = 0; q < 2; q++) {
                Region A = pass == 0 ? r[q][0] : r[0][q], B = pass == 0 ? r[q][1] : r[1][q];
                double border = pass == 0 ? B.originX : B.originZ;
                double along0 = pass == 0 ? B.originZ : B.originX;
                for (double t = 0.5; t < n * cell; t += 1.0) {
                    double x = pass == 0 ? border : along0 + t, z = pass == 0 ? along0 + t : border;
                    double ha = A.smoothHeight(A.toU(x - (pass == 0 ? 1e-6 : 0)), A.toV(z - (pass == 1 ? 1e-6 : 0)));
                    double hb = B.smoothHeight(B.toU(x), B.toV(z));
                    pts++;
                    if (Math.max(ha, hb) > 0) landPts++;
                    worst = Math.max(worst, Math.abs(ha - hb));
                    // Step across the border (1 block) against a step 40 blocks inside A.
                    double xa = pass == 0 ? x - 0.5 : x, za = pass == 1 ? z - 0.5 : z, xb = pass == 0 ? x + 0.5 : x, zb = pass == 1 ? z + 0.5 : z;
                    sumStep += Math.abs(B.smoothHeight(B.toU(xb), B.toV(zb)) - A.smoothHeight(A.toU(xa), A.toV(za)));
                    double xi = pass == 0 ? x - 40 : x, zi = pass == 1 ? z - 40 : z;
                    sumIn += Math.abs(A.smoothHeight(A.toU(xi + (pass == 0 ? 1 : 0)), A.toV(zi + (pass == 1 ? 1 : 0))) - A.smoothHeight(A.toU(xi), A.toV(zi)));
                }
            }
            System.out.printf(Locale.ROOT, "%s borders: land %.0f %% of them; largest gap at the border %.3f blocks; mean step across %.3f, 40 blocks inside %.3f%n",
                pass == 0 ? "x" : "z", 100 * landPts / pts, worst, sumStep / pts, sumIn / pts);
        }
        // Picture.
        int W = 2 * n;
        int[] img = new int[W * W];
        float[] hh = new float[W * W];
        for (int b = 0; b < 2; b++) for (int a = 0; a < 2; a++) {
            Region R = r[b][a];
            for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) hh[(b * n + j) * W + a * n + i] = R.height[j * n + i];
        }
        for (int y = 0; y < W; y++) for (int x = 0; x < W; x++) {
            int k = y * W + x;
            float h = hh[k];
            int col;
            if (h < 0) col = Png.mix(Png.rgb(0.3, 0.5, 0.8), Png.rgb(0.05, 0.1, 0.35), Math.min(1, -h / 60.0));
            else {
                double e = Math.min(1, h / 250.0);
                col = e < 0.5 ? Png.mix(Png.rgb(0.3, 0.55, 0.25), Png.rgb(0.7, 0.65, 0.4), e * 2) : Png.mix(Png.rgb(0.7, 0.65, 0.4), Png.rgb(0.95, 0.95, 0.95), (e - 0.5) * 2);
                if (x > 0 && y > 0) col = Png.shade(col, Math.max(0.55, Math.min(1.4, 1.0 + (h - hh[k - 1] + h - hh[k - W]) / 12.0)));
                Region R = r[y / n][x / n];
                int a = R.netIndex(x % n, y % n);
                if (R.net.hasEdge(a) && R.net.edgeHalfWidth(a) >= 2.5) col = Png.rgb(0.15, 0.35, 0.95);
            }
            if ((x == n || y == n) && ((x + y) % 32 < 3)) col = Png.rgb(1, 0, 1);
            img[k] = col;
        }
        new java.io.File("out").mkdirs();
        Png.write("out/seam_" + seed + ".png", W, W, img);
    }
}
