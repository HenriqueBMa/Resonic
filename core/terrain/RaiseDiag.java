package core.terrain;

import core.rivers.ColumnPatch;
import java.util.Locale;

/**
 * Diagnostic: where do rivers RAISE terrain above its natural height (levees,
 * banks built up to hold water)? The user's rule is that this should not happen.
 *
 *   java -cp out/classes core.terrain.RaiseDiag <seed> [x z radius [yScale [xzScale]]]
 *
 * With a position: prints a map around it, 2 blocks per character:
 *   ~ river/lake water   1..9 dry column raised by that many blocks   . natural
 * Always prints statistics over a 1024 x 1024 window around (0, 0) of region (0, 0)
 * (or around the position): dry columns raised by 1, 2, 3+ blocks.
 */
public final class RaiseDiag {
    public static void main(String[] args) {
        long seed = Long.parseLong(args[0]);
        int cx = args.length > 2 ? Integer.parseInt(args[1]) : 0, cz = args.length > 2 ? Integer.parseInt(args[2]) : 0;
        int radius = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        WorldSettings s = new WorldSettings();
        if (args.length > 5) s.xzScale = Double.parseDouble(args[5]);
        if (args.length > 4) {
            s.yScale = Double.parseDouble(args[4]);
            s.maxY = (int) Math.ceil((63 + 257 * s.yScale) / 16.0) * 16;
            s.minY = -64;                                             // as every Resonic height tier
        }
        s.freeze();
        WorldModel world = new WorldModel(seed, s);
        Region r = world.regionAt(cx, cz);

        // ---- statistics over a 1024 x 1024 window ---------------------------------
        int size = 1024, x0 = (cx - size / 2) & ~15, z0 = (cz - size / 2) & ~15;
        int[] raised = new int[size * size];
        ColumnPatch p = r.rasterizer.rasterize(x0, z0, size, size, raised);
        int wet = 0, r1 = 0, r2 = 0, r3 = 0, max = 0, maxAt = -1, pondCols = 0, ponds = 0;
        for (int i = 0; i < size * size; i++) {
            if ((p.flags[i] & ColumnPatch.POND) == 0) continue;
            pondCols++;
            int x = i % size, z = i / size;   // count a pond once: at its first column in scan order
            boolean first = (x == 0 || (p.flags[i - 1] & ColumnPatch.POND) == 0) && (z == 0 || (p.flags[i - size] & ColumnPatch.POND) == 0);
            if (first) ponds++;
        }
        for (int i = 0; i < size * size; i++) {
            if (p.hasWater(i) && (p.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0) wet++;
            int v = raised[i];
            if (v >= 1) r1++;
            if (v >= 2) r2++;
            if (v >= 3) r3++;
            if (v > max) { max = v; maxAt = i; }
        }
        {
            // Lakes whose water lies (mostly) inside the window, by size.
            java.util.List<int[]> all = r.rasterizer.depressionLakeList();
            java.util.List<Integer> sizes = new java.util.ArrayList<>();
            for (int[] l : all) {
                int lcx = l[2] + l[4] / 2, lcz = l[3] + l[5] / 2;
                if (lcx >= x0 && lcz >= z0 && lcx < x0 + size && lcz < z0 + size) sizes.add(l[0]);
            }
            java.util.Collections.sort(sizes);
            int tiny = 0, small = 0, mid = 0, big = 0;
            for (int sz : sizes) { if (sz < 10) tiny++; else if (sz < 60) small++; else if (sz < 400) mid++; else big++; }
            System.out.printf(Locale.ROOT, "depression lakes in the window: %d (water columns %d); by area: <10: %d, 10-59: %d, 60-399: %d, 400+: %d; largest %s%n",
                sizes.size(), pondCols, tiny, small, mid, big, sizes.isEmpty() ? "-" : sizes.subList(Math.max(0, sizes.size() - 5), sizes.size()).toString());
        }
        System.out.printf(Locale.ROOT, "window %d x %d at (%d, %d): %d river/lake columns; dry columns raised >=1: %d, >=2: %d, >=3: %d; max %d at (%d, %d)%n",
            size, size, x0, z0, wet, r1, r2, r3, max, maxAt < 0 ? 0 : x0 + maxAt % size, maxAt < 0 ? 0 : z0 + maxAt / size);

        if (radius <= 0) return;
        // ---- map around the position ---------------------------------------------
        for (int z = cz - radius; z <= cz + radius; z += 2) {
            StringBuilder sb = new StringBuilder();
            for (int x = cx - radius; x <= cx + radius; x += 2) {
                int i = (z - z0) * size + (x - x0);
                if (x < x0 || z < z0 || x >= x0 + size || z >= z0 + size) { sb.append(' '); continue; }
                char ch;
                if (Math.abs(x - cx) <= 1 && Math.abs(z - cz) <= 1) ch = '@';
                else if (p.hasWater(i)) ch = (p.flags[i] & ColumnPatch.OCEAN) != 0 ? 'o' : (p.flags[i] & ColumnPatch.POND) != 0 ? 'p' : '~';
                else if (raised[i] > 0) ch = (char) ('0' + Math.min(9, raised[i]));
                else ch = '.';
                sb.append(ch);
            }
            System.out.println(sb);
        }
        int i = (cz - z0) * size + (cx - x0);
        System.out.printf("at the position: ground y %d, water y %s%n", p.groundY[i], p.hasWater(i) ? String.valueOf(p.waterY[i]) : "-");
        // Close-up, 1 block per cell: ground y (last 2 digits) for dry columns,
        // "w" + still-water y (last digit) for water, raise in brackets.
        if (radius <= 12) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                StringBuilder sb = new StringBuilder();
                for (int x = cx - radius; x <= cx + radius; x++) {
                    int k = (z - z0) * size + (x - x0);
                    if (p.hasWater(k)) sb.append(String.format(Locale.ROOT, " w%02d%s", Math.floorMod(p.poolY[k], 100), p.flow[k] > 0 ? "f" : " "));
                    else sb.append(String.format(Locale.ROOT, " %3d%s", p.groundY[k], raised[k] > 0 ? "+" + raised[k] : "  ").substring(0, 5));
                }
                System.out.println(sb);
            }
        }
    }
}
