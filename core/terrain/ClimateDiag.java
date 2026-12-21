package core.terrain;

/**
 * Diagnostic: how temperature spreads over the land, in vanilla's five bins
 * (frozen, cold, temperate, warm, hot).
 *
 *   java -cp out/classes core.terrain.ClimateDiag <seed[,seed...]> [xz [y [landType [landSize]]]] [window] [radius]
 *
 * 1. THEMES (fast, node grid): for each of the 3 x 3 regions around the
 *    origin (one continent, island group or so each), the bins that cover at
 *    least THEME_SHARE of its land below the mountains. A continent should
 *    show one or two such "temperature themes". Summed over all given seeds.
 * 2. WINDOWS (slow, real climate lookups; only for a single seed and window
 *    > 0): land per bin within radius (default 12288) of the origin, split
 *    into land below 90 base blocks (ordinary and plateau biomes, where snowy
 *    plains, ice spikes and snowy taiga live) and mountains; and the share of
 *    square windows of the given side (default 2600, the size of the maps
 *    players use) that hold some lowland of each bin.
 *    -Dmap=file.png draws the window around the origin, 4 blocks per pixel
 *    (-Dmapscale=n: n blocks per pixel)
 *    (frozen white, cold blue, temperate green, warm yellow, hot orange;
 *    mountains darker; sea dark blue).
 */
public final class ClimateDiag {
    static final double THEME_SHARE = 0.15;
    static final String[] NAMES = {"frozen", "cold", "temperate", "warm", "hot"};

    static int bin(double t) {
        return t < -0.45 ? 0 : t < -0.15 ? 1 : t < 0.2 ? 2 : t < 0.55 ? 3 : 4;
    }

    public static void main(String[] args) {
        String[] seeds = args[0].split(",");
        int window = args.length > 5 ? Integer.parseInt(args[5]) : 2600;
        int radius = args.length > 6 ? Integer.parseInt(args[6]) : 12288;
        int[] themeCount = new int[6];
        int regions = 0, frozenTheme = 0, originFrozen = 0, seedsWithFrozen = 0;
        long[] binLand = new long[5];
        long land = 0;
        for (String sd : seeds) {
            long seed = Long.parseLong(sd.trim());
            String[] a = args.clone();
            a[0] = sd;
            WorldSettings s = TerrainDemo.settingsFrom(a);
            WorldModel world = new WorldModel(seed, s);
            StringBuilder line = new StringBuilder();
            boolean anyFrozen = false;
            for (int rz = -1; rz <= 1; rz++) {
                for (int rx = -1; rx <= 1; rx++) {
                    Region r = world.region(rx, rz);
                    int[] bins = new int[5];
                    int n = 0;
                    for (int j = 0; j < r.n; j += 2) {
                        for (int i = 0; i < r.n; i += 2) {
                            int k = j * r.n + i;
                            if (r.cont[k] <= 0 || r.height[k] < 0) continue;
                            double elev = r.height[k] / s.yScale;
                            if (elev >= 90) continue;
                            int b = bin(WorldModel.temperatureParam(r.temp[k], elev));
                            bins[b]++;
                            n++;
                        }
                    }
                    if (n == 0) continue;
                    regions++;
                    land += n;
                    int themes = 0;
                    StringBuilder names = new StringBuilder();
                    for (int b = 0; b < 5; b++) {
                        binLand[b] += bins[b];
                        if (bins[b] >= THEME_SHARE * n) {
                            themes++;
                            names.append(names.length() == 0 ? "" : "+").append(NAMES[b]);
                        }
                    }
                    themeCount[Math.min(5, themes)]++;
                    if (bins[0] >= THEME_SHARE * n) { frozenTheme++; anyFrozen = true; }
                    if (rx == 0 && rz == 0 && bins[0] >= 0.05 * n) originFrozen++;
                    line.append(String.format(" [%d,%d] %s", rx, rz, names));
                }
            }
            if (anyFrozen) seedsWithFrozen++;
            System.out.println("seed " + seed + ":" + line);
        }
        System.out.printf("themes per region (bins with >= %.0f %% of its land below the mountains), %d regions:%n", 100 * THEME_SHARE, regions);
        for (int t = 1; t <= 5; t++) if (themeCount[t] > 0) System.out.printf("  %d theme%s: %d regions (%.0f %%)%n", t, t == 1 ? "" : "s", themeCount[t], 100.0 * themeCount[t] / regions);
        System.out.printf("  regions with a frozen theme: %d (%.0f %%); seeds with one among their 9 regions: %d of %d; origin region with >= 5 %% frozen land: %d%n",
            frozenTheme, 100.0 * frozenTheme / Math.max(1, regions), seedsWithFrozen, seeds.length, originFrozen);
        System.out.print("  land below the mountains by bin:");
        for (int b = 0; b < 5; b++) System.out.printf(" %s %.1f %%", NAMES[b], 100.0 * binLand[b] / Math.max(1, land));
        System.out.println();
        if (seeds.length == 1 && window > 0) windows(Long.parseLong(seeds[0].trim()), TerrainDemo.settingsFrom(args), window, radius);
    }

    private static void windows(long seed, WorldSettings s, int window, int radius) {
        WorldModel world = new WorldModel(seed, s);
        final int step = 32;
        int nw = Math.max(1, 2 * radius / window);
        int[][] winLow = new int[nw * nw][5];
        int[] winLand = new int[nw * nw];
        long[] low = new long[5], high = new long[5];
        long land = 0;
        for (int z = -radius; z < radius; z += step) {
            for (int x = -radius; x < radius; x += step) {
                WorldModel.ClimateSample c = world.climate(x, z);
                if (!c.land) continue;
                double elev = (c.surfaceY - (s.seaLevel - 1)) / s.yScale;
                if (elev < 0) continue;
                int t = bin(c.temperature);
                land++;
                int wi = Math.min(nw - 1, (x + radius) / window), wj = Math.min(nw - 1, (z + radius) / window);
                int w = wj * nw + wi;
                winLand[w]++;
                if (elev < 90) { low[t]++; winLow[w][t]++; }
                else high[t]++;
            }
        }
        System.out.printf("windows: %d land samples within %d blocks%n", land, radius);
        for (int t = 0; t < 5; t++) {
            System.out.printf("  %-9s  lowland %5.1f%%   mountains %5.1f%%%n", NAMES[t],
                100.0 * low[t] / Math.max(1, land), 100.0 * high[t] / Math.max(1, land));
        }
        int counted = 0;
        int[] has = new int[5];
        for (int w = 0; w < nw * nw; w++) {
            if (winLand[w] < 50) continue;            // mostly sea
            counted++;
            for (int t = 0; t < 5; t++) if (winLow[w][t] >= 0.01 * winLand[w]) has[t]++;
        }
        System.out.printf("  %d windows of %d x %d blocks with land; share of them with lowland of each bin:%n", counted, window, window);
        for (int t = 0; t < 5; t++) System.out.printf("    %-9s %5.1f%%%n", NAMES[t], 100.0 * has[t] / Math.max(1, counted));

        String map = System.getProperty("map");
        if (map != null) {
            int bpp = Integer.getInteger("mapscale", 4);                     // blocks per pixel
            int px = window / bpp;
            int[] rgb = new int[px * px];
            int[] col = {0xF4F8FF, 0x7FB2E0, 0x5FAF4F, 0xD8C84A, 0xE07A2F};
            for (int j = 0; j < px; j++) {
                for (int i = 0; i < px; i++) {
                    int x = -window / 2 + i * bpp, z = -window / 2 + j * bpp;
                    WorldModel.ClimateSample c = world.climate(x, z);
                    double elev = (c.surfaceY - (s.seaLevel - 1)) / s.yScale;
                    if (!c.land || elev < 0) { rgb[j * px + i] = 0x1E3A6E; continue; }
                    int t = bin(c.temperature);
                    rgb[j * px + i] = elev < 90 ? col[t] : core.util.Png.shade(col[t], 0.65);
                }
            }
            try {
                core.util.Png.write(map, px, px, rgb);
                System.out.println("  wrote " + map);
            } catch (java.io.IOException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
