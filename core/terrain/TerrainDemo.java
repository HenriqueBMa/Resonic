package core.terrain;

import core.rivers.ColumnPatch;
import core.rivers.RiverDemo;
import core.rivers.RiverNetwork;
import core.rivers.SealPass;
import core.util.Hash;
import core.util.Noise;
import core.util.Png;

/**
 * Renders the full generator without Minecraft and checks its guarantees.
 *
 *   javac -d out/classes core/util/*.java core/rivers/*.java core/terrain/*.java
 *   java -cp out/classes core.terrain.TerrainDemo [seed] [xzScale] [yScale]
 *
 * Images (out/):
 *   terrain_relief.png   region (0,0): shaded elevation, rivers, lakes (2 px per node)
 *   terrain_biomes.png   same area coloured by biome
 *   terrain_detail.png   768 x 768 blocks at block resolution, final columns
 *   terrain_world.png    3 x 3 regions at reduced resolution: continents, twins, archipelagos
 * Checks: water invariants, chunk-order independence, region-border equality,
 * determinism. Must end with ALL CHECKS PASSED.
 */
public final class TerrainDemo {
    /** Settings from the command line: [seed] [xzScale] [yScale] [landType] [landSize]. */
    static WorldSettings settingsFrom(String[] args) {
        WorldSettings s = new WorldSettings();
        if (args.length > 1) s.xzScale = Double.parseDouble(args[1]);
        if (args.length > 2) {
            s.yScale = Double.parseDouble(args[2]);
            s.maxY = (int) Math.ceil((63 + 257 * s.yScale) / 16.0) * 16;
            s.minY = -64;                                             // as every Resonic height tier
        }
        // Optional: land type (0 continents, 1 island, 2 archipelago) and land size in blocks.
        if (args.length > 3) s.landType = Integer.parseInt(args[3]);
        if (args.length > 4) s.landSizeBlocks = Double.parseDouble(args[4]);
        return s.freeze();
    }

    public static void main(String[] args) throws Exception {
        long seed = args.length > 0 ? Long.parseLong(args[0]) : 2026L;
        WorldSettings s = settingsFrom(args);
        boolean ok = true;

        WorldModel world = new WorldModel(seed, s);
        long t0 = System.nanoTime();
        Region r = world.region(0, 0);
        System.out.printf("region (0,0): %d x %d nodes, %.0f blocks per side, generated in %.0f ms%n",
            r.n, r.n, s.regionSize(), (System.nanoTime() - t0) / 1e6);

        // ---- statistics ---------------------------------------------------------
        int land = 0, riverNodes = 0;
        float maxH = 0;
        for (int c = 0; c < r.n * r.n; c++) {
            if (r.height[c] >= 0) land++;
            if (r.net.halfWidth[c] > 0) riverNodes++;
            maxH = Math.max(maxH, r.height[c]);
        }
        System.out.printf("   land %.0f%%, highest node y=%d, %d river nodes, %d lakes%n",
            100.0 * land / (r.n * r.n), Math.round(maxH) + s.seaLevel, riverNodes, r.net.lakeLevel.length);

        writeRelief(r, "out/terrain_relief.png");
        t0 = System.nanoTime();
        writeBiomes(world, r, "out/terrain_biomes.png");
        System.out.printf("   biome map: %.0f ns per query%n", (System.nanoTime() - t0) / (4.0 * r.n * r.n));

        // ---- detail window around a mid-course river ----------------------------
        int best = -1;
        for (int c : r.net.flow.order) {
            double base = r.height[c] / s.yScale;
            if (base > 15 && base < 70 && (best < 0 || r.net.flow.discharge[c] > r.net.flow.discharge[best])) best = c;
        }
        if (best < 0) best = r.n * r.n / 2 + r.n / 2;
        int size = 768;
        int dx0 = ((int) (r.originX + (best % r.n + 0.5) * r.cell) - size / 2) & ~15;
        int dz0 = ((int) (r.originZ + (best / r.n + 0.5) * r.cell) - size / 2) & ~15;
        t0 = System.nanoTime();
        ColumnPatch whole = r.rasterizer.rasterize(dx0, dz0, size, size);
        System.out.printf("   block columns: %.3f ms per chunk%n", (System.nanoTime() - t0) / 1e6 / (size * size / 256.0));
        RiverDemo.writeDetail(whole, s.rivers, "out/terrain_detail.png");

        // ---- check: invariants ----------------------------------------------------
        int[] ground = new int[size * size], level = new int[size * size];
        int rocks = 0, water = 0;
        for (int i = 0; i < size * size; i++) {
            ground[i] = whole.groundY[i] - s.rivers.seaTopY;
            level[i] = whole.hasWater(i) ? whole.waterY[i] - s.rivers.seaTopY : SealPass.NONE;
            if ((whole.flags[i] & ColumnPatch.ROCK) != 0) rocks++;
            if ((whole.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0) water++;
        }
        int[] v = SealPass.verify(whole, s.rivers.seaTopY);
        ok &= report("water invariants I1, I2, I3 in the detail window", v[0] + v[1] + v[2] == 0, v[0] + v[1] + v[2]);
        System.out.printf("   %d river/lake columns, %d rocks; ramps %d, step feet %d, unfed flowing blocks %d%n", water, rocks, v[4], v[5], v[3]);

        // ---- check: surface ramps change water only, never terrain --------------------
        WorldSettings flat = settingsFrom(args);
        flat.rivers.maxRamp = 0;
        ColumnPatch plain = new WorldModel(seed, flat).region(0, 0).rasterizer.rasterize(dx0, dz0, size, size);
        int terrainDiff = 0, surfaceDiff = 0;
        for (int i = 0; i < size * size; i++) {
            if (plain.groundY[i] != whole.groundY[i] || plain.poolY[i] != whole.poolY[i]
                || plain.flags[i] != whole.flags[i] || plain.sealBottomY[i] != whole.sealBottomY[i]) terrainDiff++;
            if (plain.waterY[i] != whole.waterY[i]) surfaceDiff++;
        }
        ok &= report("surface ramps leave ground, banks and still water unchanged", terrainDiff == 0, terrainDiff);
        System.out.printf("   %d columns get a sloping water surface from the ramps%n", surfaceDiff);

        // ---- check: chunk order independence through WorldModel ---------------------
        WorldModel other = new WorldModel(seed, s);
        int chunks = size / 16, mism = 0;
        for (int k = chunks * chunks - 1; k >= 0; k--) {
            int q = (int) ((Hash.of(seed, k) >>> 1) % (chunks * chunks));   // pseudo-random order, with repeats
            int cx = (dx0 >> 4) + q % chunks, cz = (dz0 >> 4) + q / chunks;
            ColumnPatch cp = other.chunk(cx, cz);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int a = z * 16 + x, b = ((q / chunks) * 16 + z) * size + (q % chunks) * 16 + x;
                    if (whole.heads != null && whole.heads[b] != null) continue;   // raised later by WorldModel.roundHeads, from other chunks
                    if (cp.groundY[a] != whole.groundY[b] || cp.waterY[a] != whole.waterY[b] || cp.flags[a] != whole.flags[b] || cp.poolY[a] != whole.poolY[b] || cp.flow[a] != whole.flow[b]) mism++;
                }
            }
        }
        ok &= report("chunks from a second WorldModel in random order match", mism == 0, mism);

        // ---- check: region border -----------------------------------------------------
        // Rasterize the same strip across the border between regions (0,0) and
        // (1,0), once with each region's rasterizer. They must agree exactly.
        Region east = world.region(1, 0);
        int bx = (int) Math.floor(Region.originOfX(1, s)) - 32;
        int borderMism = 0;
        for (int k = 0; k < 24; k++) {
            int bz = (int) (r.originZ + s.regionSize() * (k + 0.5) / 24.0) & ~15;
            ColumnPatch a = r.rasterizer.rasterize(bx, bz, 64, 16), b = east.rasterizer.rasterize(bx, bz, 64, 16);
            if (!a.contentEquals(b)) borderMism++;
        }
        ok &= report("both regions compute identical columns along their shared border", borderMism == 0, borderMism);

        // ---- check: determinism ---------------------------------------------------------
        Region again = RegionGenerator.generate(seed, s, 0, 0);
        boolean same = java.util.Arrays.equals(again.height, r.height) && java.util.Arrays.equals(again.net.level, r.net.level)
            && java.util.Arrays.equals(again.humid, r.humid);
        ok &= report("regenerating the region gives identical data", same, 1);

        // ---- world map: 3 x 3 regions at low resolution -----------------------------------
        writeWorldMap(seed, "out/terrain_world.png");

        System.out.println(ok ? "ALL CHECKS PASSED" : "SOME CHECKS FAILED");
        if (!ok) System.exit(1);
    }

    static boolean report(String name, boolean pass, int count) {
        System.out.println((pass ? "[ok]   " : "[FAIL] ") + name + (pass ? "" : "  (violations: " + count + ")"));
        return pass;
    }

    // ----------------------------------------------------------------------------
    // Images
    // ----------------------------------------------------------------------------

    /** Hill shading factor from node heights (light from the north-west). */
    static double shade(Region r, int i, int j, double strength) {
        int n = r.n;
        int i1 = Math.min(n - 1, i + 1), j1 = Math.min(n - 1, j + 1), i0 = Math.max(0, i - 1), j0 = Math.max(0, j - 1);
        double dzdx = (r.height[j * n + i1] - r.height[j * n + i0]) / r.settings.yScale;
        double dzdz = (r.height[j1 * n + i] - r.height[j0 * n + i]) / r.settings.yScale;
        return Noise.clamp(1.0 - strength * (dzdx + dzdz), 0.45, 1.5);
    }

    static int reliefColor(Region r, int c) {
        double base = r.height[c] / r.settings.yScale;
        if (base < 0) return Png.mix(0x4A86C5, 0x16305C, Math.min(1, -base / 45.0));
        if (r.net.lakeId[c] >= 0) return 0x4C9BE8;
        int col;
        if (base < 2) col = 0xD8CFA0;
        else if (base < 35) col = Png.mix(0x79AB5A, 0x4F8C3D, base / 35);
        else if (base < 90) col = Png.mix(0x4F8C3D, 0x9A8F5C, (base - 35) / 55);
        else if (base < 150) col = Png.mix(0x9A8F5C, 0x8C8C8C, (base - 90) / 60);
        else col = Png.mix(0x8C8C8C, 0xFFFFFF, Math.min(1, (base - 150) / 50));
        return col;
    }

    static void drawRivers(Region r, int[] img, int W, double pxPerNode) {
        RiverNetwork net = r.net;
        RiverNetwork.Edge e = new RiverNetwork.Edge();
        for (int a = 0; a < r.n * r.n; a++) {
            if (!net.hasEdge(a)) continue;
            net.edge(a, e);
            int steps = (int) (e.arcLen / r.cell * pxPerNode * 2) + 2;
            double[] pt = new double[4];
            for (int q = 0; q <= steps; q++) {
                double t = q / (double) steps;
                net.curvePoint(a, t, pt);
                double x = pt[0] / r.cell * pxPerNode, y = pt[1] / r.cell * pxPerNode;
                double hw = (e.wa + (e.wb - e.wa) * t) / r.cell * pxPerNode;
                int rad = (int) Math.floor(hw);
                int col = hw < 0.25 ? 0x4F8FD8 : 0x1E5FD0;
                for (int dy = -rad; dy <= rad; dy++) {
                    for (int dx = -rad; dx <= rad; dx++) {
                        int xx = (int) x + dx, yy = (int) y + dy;
                        if (xx >= 0 && yy >= 0 && xx < W && yy < W) img[yy * W + xx] = col;
                    }
                }
            }
        }
    }

    static void writeRelief(Region r, String path) throws Exception {
        int S = 2, W = r.n * S;
        int[] img = new int[W * W];
        for (int y = 0; y < W; y++) {
            for (int x = 0; x < W; x++) {
                int i = x / S, j = y / S, c = j * r.n + i;
                int col = reliefColor(r, c);
                img[y * W + x] = r.height[c] < 0 || r.net.lakeId[c] >= 0 ? col : Png.shade(col, shade(r, i, j, 0.045));
            }
        }
        drawRivers(r, img, W, S);
        Png.write(path, W, W, img);
        System.out.println("wrote " + path);
    }

    static void writeBiomes(WorldModel world, Region r, String path) throws Exception {
        int S = 2, W = r.n * S;
        int[] img = new int[W * W];
        for (int y = 0; y < W; y++) {
            for (int x = 0; x < W; x++) {
                int bx = (int) Math.floor(r.originX + (x + 0.5) / S * r.cell), bz = (int) Math.floor(r.originZ + (y + 0.5) / S * r.cell);
                BiomeId b = world.surfaceBiome(bx, bz);
                int i = x / S, j = y / S;
                img[y * W + x] = r.height[j * r.n + i] < 0 ? b.color : Png.shade(b.color, shade(r, i, j, 0.03));
            }
        }
        drawRivers(r, img, W, S);
        Png.write(path, W, W, img);
        System.out.println("wrote " + path);
    }

    static void writeWorldMap(long seed, String path) throws Exception {
        WorldSettings s = new WorldSettings();
        s.regionCells = 192;
        s.freeze();
        int n = s.regionCells, W = n * 3;
        int[] img = new int[W * W];
        long t0 = System.nanoTime();
        for (int rz = -1; rz <= 1; rz++) {
            for (int rx = -1; rx <= 1; rx++) {
                Region r = RegionGenerator.generate(seed, s, rx, rz);
                for (int j = 0; j < n; j++) {
                    for (int i = 0; i < n; i++) {
                        int c = j * n + i;
                        int col = reliefColor(r, c);
                        if (r.height[c] >= 0 && r.net.lakeId[c] < 0) col = Png.shade(col, shade(r, i, j, 0.04));
                        if (r.net.halfWidth[c] > 3) col = 0x1E5FD0;
                        img[((rz + 1) * n + j) * W + (rx + 1) * n + i] = col;
                    }
                }
            }
        }
        System.out.printf("   9 regions of %d x %d nodes: %.0f ms each%n", n, n, (System.nanoTime() - t0) / 9e6);
        Png.write(path, W, W, img);
        System.out.println("wrote " + path);
    }
}
