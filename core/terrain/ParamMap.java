package core.terrain;

import core.rivers.RiverNetwork;
import core.rivers.SealPass;
import core.rivers.TerrainSource;
import core.util.Noise;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * An interactive map of everything that shapes the terrain around a point
 * (the user, 2026-11-19: "let me see through a map all the parameters used
 * when deciding terrain ... on top of a map of height+rivers", for whichever
 * world they are on): one self-contained HTML page, images inline, nothing
 * fetched from the network. A relief map (natural ground, hill-shaded) with
 * rivers and lakes, and any one parameter as a coloured overlay on it;
 * hovering shows every parameter at that spot.
 *
 * Everything comes from the WorldModel it is given, so the map is of that
 * world: its seed and all its settings. In game: /resonic map [radius]
 * (the mod adds the biome layer, which needs vanilla's biome table). Offline,
 * with default settings and no biome layer:
 *   java -cp out/classes core.terrain.ParamMap seed x z [radius] [out.html]
 *
 * The relief is at most `pixels` wide (DEFAULT_PIXELS; blocks per pixel grow with the
 * radius); parameters are sampled every P relief pixels: the node fields
 * they come from are smooth at that scale. The ground shown is the natural
 * ground (TerrainSampler, as the rasterizer starts from), before rivers cut
 * their valleys: drawing the carved ground would mean rasterizing the whole
 * area block by block.
 */
public final class ParamMap {
    private ParamMap() {}

    /** Surface biome name at block (x, z), for the biome layer (the mod asks vanilla's biome table). */
    public interface BiomeLookup {
        String biomeAt(int x, int z);

        /** The biome at (x, z) whose climate c is already known (the map asks with the climate it read there). */
        default String biomeOf(WorldModel.ClimateSample c, int x, int z) {
            return biomeAt(x, z);
        }
    }

    /**
     * Side of the relief in pixels unless asked otherwise (/resonic map radius
     * pixels). 1024 until 0.1.3; the user asked for about 2600. Drawing time
     * grows with its square (2600: about 6.5 times the samples of 1024), so it
     * is a parameter, MIN_PIXELS .. MAX_PIXELS. The relief never gets finer
     * than one block per pixel.
     */
    public static final int DEFAULT_PIXELS = 2600, MIN_PIXELS = 256, MAX_PIXELS = 4096;
    /**
     * Largest radius (blocks) a map may cover: a whole continent at horizontal
     * scale 4 (20000 to 26000 blocks across) with room round it (the user,
     * 2026-11-22: "/resonic map 20000 or something, just big enough that whole
     * scale 4 continents fit in it"; 8192 before). At the largest a pixel is
     * 64 blocks, and every region the map touches is generated (at scale 1, a
     * map 65536 blocks across touches 64 of them: minutes).
     */
    public static final int MAX_RADIUS = 32768;
    /** Relief pixels per parameter pixel. */
    static final int P = 2;
    /** Lakes in hollows are looked for only up to this radius: finding them samples every block of ground (about 30 s for a radius of 4096). */
    static final int HOLLOW_LAKES_RADIUS = 2048;

    /** One parameter over the parameter grid, with how the page shows it. */
    private static final class Layer {
        final String key, group, name, unit, cmap, desc;
        final int decimals;
        final boolean landOnly;
        final float[] v;
        double min, max, mid = Double.NaN;
        double[] ticks = {};
        String[] tickNames = {};
        /** Categories of a "cat" layer that is not the biome layer: names and colours (#rrggbb) by value; value 0 is shown as nothing. */
        List<String> cats, catColors;
        /** Value 0 is shown as nothing (layers that only cover some places, e.g. the deltas). */
        boolean hideZero;
        /** Listed in the table on the right only, not offered as an overlay. */
        boolean tableOnly;

        Layer(String key, String group, String name, String unit, int decimals, String cmap, boolean landOnly, String desc, int n) {
            this.key = key; this.group = group; this.name = name; this.unit = unit; this.decimals = decimals;
            this.cmap = cmap; this.landOnly = landOnly; this.desc = desc; this.v = new float[n];
        }

        Layer range(double min, double max) { this.min = min; this.max = max; return this; }
        Layer mid(double mid) { this.mid = mid; return this; }
        Layer ticks(double[] t, String[] names) { this.ticks = t; this.tickNames = names; return this; }

        /** Range from the data (land only where landOnly), rounded outwards; a fixed bound wins where given (NaN = from data). */
        void fit(double lo, double hi, boolean[] sea) {
            double a = Double.MAX_VALUE, b = -Double.MAX_VALUE;
            for (int k = 0; k < v.length; k++) {
                if (landOnly && sea[k]) continue;
                a = Math.min(a, v[k]);
                b = Math.max(b, v[k]);
            }
            if (a > b) { a = 0; b = 1; }
            double step = b - a < 10 ? 0.1 : 1;                          // round outwards to tenths for small ranges
            min = Double.isNaN(lo) ? Math.floor(a / step) * step : lo;
            max = Double.isNaN(hi) ? Math.ceil(b / step) * step : hi;
            if (max <= min) max = min + step;
        }
    }

    /**
     * The page for the area within radius blocks of (cx, cz).
     * @param biomes surface biome names, or null for no biome layer
     * @param title  shown at the top (the world's name)
     */
    public static String html(WorldModel world, int cx, int cz, int radius, BiomeLookup biomes, String title) {
        return html(world, cx, cz, radius, DEFAULT_PIXELS, biomes, title);
    }

    /**
     * How a map being drawn is getting on (the user, 2026-12-10: "resonic map can
     * take a long time sometimes, would it be possible to present intermediate
     * results while it is not ready? ... also showing what was being loaded at
     * the current stage"). Called from the map's threads, often: the receiver
     * decides when to show it (see progressPage).
     */
    public interface Progress {
        /**
         * @param stage   what is being done now
         * @param done    share of this stage done, 0 .. 1, or NaN if unknown
         * @param preview pictures to show stacked (PNG data URLs, the first at the bottom), or null to keep the last ones
         * @param caption what the pictures show (with preview)
         */
        void update(String stage, double done, String[] preview, String caption);
    }

    /** Regions a map of radius r round (cx, cz) touches. */
    static int regionCount(int cx, int cz, int r, WorldSettings s) {
        return (Region.regionOfX(cx + r + 64, s) - Region.regionOfX(cx - r - 64, s) + 1) * (Region.regionOfZ(cz + r + 64, s) - Region.regionOfZ(cz - r - 64, s) + 1);
    }

    /** Up to this many regions a map runs without keeping them (the world's cache holds 6). */
    static final int UNKEPT_OK = 4;

    /** @param pixels side of the relief in pixels (clamped to MIN_PIXELS .. MAX_PIXELS) */
    public static String html(WorldModel world, int cx, int cz, int radius, int pixels, BiomeLookup biomes, String title) {
        return html(world, cx, cz, radius, pixels, biomes, title, null);
    }

    /** @param progress told how the map is getting on, or null */
    public static String html(WorldModel world, int cx, int cz, int radius, int pixels, BiomeLookup biomes, String title, Progress progress) {
        // Speed (the user, 2026-12-03: "speed up /resonic map as I need it to
        // test out the new terrain"). Every region the map touches is made
        // once, all at the same time, and kept until the map is done (the
        // world's cache holds 6, and a map's passes go row by row: a map over
        // more regions made them again and again, about 20 s each); then every
        // pass runs over the rows on THREADS cores. Where the regions would
        // not fit in memory (REGION_MB each) the map is drawn smaller (below).
        // Not kept, a map over more regions than the cache holds never finished (the user,
        // 2026-12-12: stuck on "Drawing the relief and lakes", only sometimes for the same seed:
        // garbage not yet collected counted as used memory, so the same map was kept one time
        // and not the next; then every pass, its rows in parallel across all the regions, made
        // them again and again). So the free memory is measured after a collection, and a map
        // whose regions still do not fit is drawn smaller, over as many as fit.
        WorldSettings s = world.settings;
        int r0 = Math.max(64, Math.min(MAX_RADIUS, radius));
        Runtime rt = Runtime.getRuntime();
        long free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory());
        if ((long) regionCount(cx, cz, r0, s) * REGION_MB * 1024 * 1024 >= free * 0.7) {
            System.gc();
            free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory());
        }
        int asked = r0;
        while (r0 > 64 && regionCount(cx, cz, r0, s) > UNKEPT_OK && (long) regionCount(cx, cz, r0, s) * REGION_MB * 1024 * 1024 >= free * 0.7)
            r0 = Math.max(64, r0 * 3 / 4);
        if (r0 < asked) {
            radius = r0;
            if (progress != null) progress.update("Not enough memory for the whole map: drawing " + r0 + " blocks round instead of " + asked, Double.NaN, null, null);
        }
        int rx0 = Region.regionOfX(cx - r0 - 64, s), rx1 = Region.regionOfX(cx + r0 + 64, s);
        int rz0 = Region.regionOfZ(cz - r0 - 64, s), rz1 = Region.regionOfZ(cz + r0 + 64, s);
        int count = (rx1 - rx0 + 1) * (rz1 - rz0 + 1);
        boolean keep = (long) count * REGION_MB * 1024 * 1024 < free * 0.7;
        final int fr0 = r0;
        java.util.concurrent.ForkJoinPool pool = new java.util.concurrent.ForkJoinPool(THREADS);
        if (progress != null) progress.update("Planning the land", Double.NaN, new String[] {coarsePreview(world, cx, cz, r0)},
            "Land (green) and sea as planned, before any region is made: no rivers, no coast shaping yet");
        long tGen = System.nanoTime();
        try {
            if (keep) {
                for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) world.pinRegion(rx, rz);
                List<int[]> todo = new ArrayList<>();
                for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) todo.add(new int[] {rx, rz});
                // Regions are made a few at a time: each needs a lot of memory while it is made.
                int at = (int) Math.max(1, Math.min(THREADS, free * 0.3 / (3L * REGION_MB * 1024 * 1024)));
                java.util.concurrent.ForkJoinPool gen = new java.util.concurrent.ForkJoinPool(at);
                try {
                    java.util.concurrent.atomic.AtomicInteger made = new java.util.concurrent.atomic.AtomicInteger();
                    if (progress != null) progress.update("Generating regions (0 of " + count + ")", 0, null, null);
                    // Each step of making a region shows (RegionGenerator.STEP; the
                    // regions are most of a big map's time), for every region being
                    // made at the moment; and as each is done, the picture shows it
                    // in relief, the rest still as planned (partialPreview).
                    java.util.Map<String, String> busy = new java.util.concurrent.ConcurrentSkipListMap<>();
                    java.util.Set<Long> ready = java.util.concurrent.ConcurrentHashMap.newKeySet();
                    Object pic = new Object();
                    gen.submit(() -> todo.parallelStream().forEach(q -> {
                        String key = q[0] + ", " + q[1];
                        if (progress != null) RegionGenerator.STEP.set(w -> {
                            busy.put(key, w);
                            progress.update("Generating regions (" + made.get() + " of " + count + " done): " + String.join("; ", busy.values()),
                                (double) made.get() / count, null, null);
                        });
                        try {
                            world.region(q[0], q[1]);
                        } finally {
                            RegionGenerator.STEP.remove();
                            busy.remove(key);
                        }
                        int n = made.incrementAndGet();
                        ready.add(((long) q[0] << 32) ^ (q[1] & 0xffffffffL));
                        if (progress != null) {
                            String[] pv = null;
                            if (n < count) synchronized (pic) { pv = new String[] {partialPreview(world, cx, cz, fr0, ready)}; }
                            progress.update("Generating regions (" + n + " of " + count + " done)" + (busy.isEmpty() ? "" : ": " + String.join("; ", busy.values())),
                                (double) n / count, pv, n + " of " + count + " regions made, in relief; the rest of the land and sea as planned");
                        }
                    })).get();
                } finally {
                    gen.shutdown();
                }
            }
            long tDraw = System.nanoTime();
            final int fRadius = radius;
            String page = pool.submit(() -> draw(world, cx, cz, fRadius, pixels, biomes, title, progress)).get();
            if (TIMING) System.err.printf(java.util.Locale.ROOT, "map: %d regions made in %.1f s, drawn in %.1f s%n", count, (tDraw - tGen) / 1e9, (System.nanoTime() - tDraw) / 1e9);
            return page;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof RuntimeException re ? re : new RuntimeException(e.getCause());
        } finally {
            pool.shutdown();
            if (keep) for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) world.unpinRegion(rx, rz);
        }
    }

    /** Most pixels a side of a preview picture has (they are rewritten often: kept small). */
    static final int PREVIEW_PIXELS = 900;

    /** Land and sea as planned (WorldModel.coarseLand) within r of (cx, cz): no region is made. A PNG data URL. */
    static String coarsePreview(WorldModel world, int cx, int cz, int r) {
        int n = Math.min(PREVIEW_PIXELS / 3, 2 * r), s = n;
        byte[] px = new byte[3 * s * s];
        java.util.stream.IntStream.range(0, s).parallel().forEach(j -> {
            for (int i = 0; i < s; i++) {
                double x = cx - r + (i + 0.5) * 2.0 * r / s, z = cz - r + (j + 0.5) * 2.0 * r / s;
                int col = world.coarseLand(x, z) ? 0x6f9a52 : 0x2f5f8f;
                int k = 3 * (j * s + i);
                px[k] = (byte) (col >> 16); px[k + 1] = (byte) (col >> 8); px[k + 2] = (byte) col;
            }
        });
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(png(s, s, 3, px));
    }

    /**
     * As coarsePreview, but the regions in `ready` (keys rx << 32 ^ rz, made
     * already: no other region is made) in relief, as the map draws it (no
     * rivers or lakes yet). A PNG data URL.
     */
    static String partialPreview(WorldModel world, int cx, int cz, int r, java.util.Set<Long> ready) {
        WorldSettings s = world.settings;
        int n = Math.min(PREVIEW_PIXELS / 2, 2 * r);
        double ys = s.yScale, top = s.heightCapBase * Math.max(0.25, s.mountainHeight);
        byte[] px = new byte[3 * n * n];
        java.util.stream.IntStream.range(0, n).parallel().forEach(j -> {
            double[] ts = new double[3];
            for (int i = 0; i < n; i++) {
                double x = cx - r + (i + 0.5) * 2.0 * r / n, z = cz - r + (j + 0.5) * 2.0 * r / n;
                int rx = Region.regionOfX(x, s), rz = Region.regionOfZ(z, s), col;
                if (ready.contains(((long) rx << 32) ^ (rz & 0xffffffffL))) {
                    world.region(rx, rz).sampler.sample(x, z, ts);
                    col = reliefColor((ts[TerrainSource.BASE] + ts[TerrainSource.DETAIL]) / ys, top);
                } else col = world.coarseLand(x, z) ? 0x6f9a52 : 0x2f5f8f;
                int k = 3 * (j * n + i);
                px[k] = (byte) (col >> 16); px[k + 1] = (byte) (col >> 8); px[k + 2] = (byte) col;
            }
        });
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(png(n, n, 3, px));
    }

    /** The relief (RGB) and the water over it (RGBA), each W x W, shrunk to at most PREVIEW_PIXELS a side: two PNG data URLs. */
    static String[] reliefPreview(byte[] relief, byte[] water, int W) {
        int f = Math.max(1, (int) Math.ceil((double) W / PREVIEW_PIXELS)), s = W / f;
        byte[] a = new byte[3 * s * s], b = new byte[4 * s * s];
        for (int j = 0; j < s; j++)
            for (int i = 0; i < s; i++) {
                int src = j * f * W + i * f, dst = j * s + i;
                System.arraycopy(relief, 3 * src, a, 3 * dst, 3);
                System.arraycopy(water, 4 * src, b, 4 * dst, 4);
            }
        return new String[] {"data:image/png;base64," + Base64.getEncoder().encodeToString(png(s, s, 3, a)),
            "data:image/png;base64," + Base64.getEncoder().encodeToString(png(s, s, 4, b))};
    }

    /**
     * The page shown while a map is drawn: it reloads itself every
     * PROGRESS_RELOAD seconds until the finished map replaces it. The stages
     * done so far (with how long each took), the one going on now (a bar if
     * its share is known) and the latest pictures.
     * @param done stages finished: {name, seconds} each
     */
    public static String progressPage(String title, int cx, int cz, int radius, List<String[]> done, String stage, double share, double seconds,
                                      String[] preview, String caption) {
        StringBuilder h = new StringBuilder(1 << 16);
        h.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta http-equiv=\"refresh\" content=\"").append(PROGRESS_RELOAD).append("\">")
         .append("<title>Drawing map: ").append(esc(title)).append("</title><style>")
         .append("body{background:#1b1d21;color:#ddd;font:14px system-ui,sans-serif;margin:24px}h1{font-size:18px;margin:0 0 4px}")
         .append(".sub{color:#999;margin-bottom:16px}.bar{width:420px;height:10px;background:#333;border-radius:5px;overflow:hidden;margin:6px 0 14px}")
         .append(".bar div{height:100%;background:#4c9be8}.done{color:#8a8;margin:2px 0}.now{font-weight:600;margin-top:8px}")
         .append(".pic{position:relative;display:inline-block;margin-top:14px;border:1px solid #444}.pic img{display:block;width:min(80vh,90vw);image-rendering:pixelated}")
         .append(".pic img+img{position:absolute;left:0;top:0}.cap{color:#999;margin-top:6px}</style></head><body>");
        h.append("<h1>Drawing the terrain map of ").append(esc(title)).append("</h1>");
        h.append("<div class=\"sub\">").append(2 * radius).append(" blocks across, centred on ").append(cx).append(", ").append(cz)
         .append(String.format(Locale.ROOT, ". %.0f s so far; this page updates itself and turns into the map when it is ready.", seconds)).append("</div>");
        for (String[] d : done) h.append("<div class=\"done\">&#10003; ").append(esc(d[0])).append(" <span style=\"color:#777\">(").append(d[1]).append(" s)</span></div>");
        h.append("<div class=\"now\">&#9654; ").append(esc(stage)).append("...</div>");
        if (!Double.isNaN(share)) h.append(String.format(Locale.ROOT, "<div class=\"bar\"><div style=\"width:%.1f%%\"></div></div>", 100 * Math.max(0, Math.min(1, share))));
        if (preview != null && preview.length > 0) {
            h.append("<div class=\"pic\">");
            for (String p : preview) h.append("<img src=\"").append(p).append("\">");
            h.append("</div><div class=\"cap\">").append(esc(caption == null ? "" : caption)).append("</div>");
        }
        return h.append("</body></html>").toString();
    }

    /** Seconds between reloads of the progress page. */
    public static final int PROGRESS_RELOAD = 2;

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** Writes value v (keeping the larger) into grid g (side n) over the disc at (cx, cz) of radius r cells, at least the cell under its centre. */
    private static void speedDisc(float[] g, int n, double cx, double cz, double r, float v) {
        int i0 = (int) Math.floor(cx - r), i1 = (int) Math.floor(cx + r), j0 = (int) Math.floor(cz - r), j1 = (int) Math.floor(cz + r);
        for (int j = Math.max(0, j0); j <= Math.min(n - 1, j1); j++)
            for (int i = Math.max(0, i0); i <= Math.min(n - 1, i1); i++) {
                double dx = i + 0.5 - cx, dz = j + 0.5 - cz;
                boolean centre = i == (int) Math.floor(cx) && j == (int) Math.floor(cz);
                if ((centre || dx * dx + dz * dz <= r * r) && v > g[j * n + i]) g[j * n + i] = v;
            }
    }
    /** Prints how long the regions and the drawing took (-Dresonic.maptiming). */
    static final boolean TIMING = System.getProperty("resonic.maptiming") != null;

    /** Cores the map uses: all but one, so the game keeps running. */
    static final int THREADS = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
    /** Memory a kept region needs (MB, measured about 86). */
    static final long REGION_MB = 95;

    private static String draw(WorldModel world, int cx, int cz, int radius, int pixels, BiomeLookup biomes, String title, Progress progress) {
        radius = Math.max(64, Math.min(MAX_RADIUS, radius));
        pixels = Math.max(MIN_PIXELS, Math.min(MAX_PIXELS, pixels));
        WorldSettings s = world.settings;
        int bpp = Math.max(1, (int) Math.ceil(2.0 * radius / pixels));
        int W = (int) Math.ceil(2.0 * radius / bpp);
        W = (W + P - 1) / P * P;
        int PW = W / P, PN = PW * PW;
        int x0 = cx - W * bpp / 2, z0 = cz - W * bpp / 2;
        boolean hollows = radius <= HOLLOW_LAKES_RADIUS;
        double ys = s.yScale;
        int seaTop = s.seaLevel - 1;
        long t0 = System.nanoTime();

        if (progress != null) progress.update("Drawing the relief and lakes", Double.NaN, null, null);
        // ---- relief: natural ground and lake water, every relief pixel ---------------
        float[] ground = new float[W * W], ice = new float[W * W], natural = new float[W * W];
        boolean[] bad = new boolean[W * W];
        byte[] water = new byte[4 * W * W];
        final int fW = W, fbpp = bpp;
        java.util.stream.IntStream.range(0, W).parallel().forEach(j -> {
            double[] tr = new double[3];
            Plates.Sample rq = new Plates.Sample();
            Object[] iceCache = new Object[1];
            double wz = z0 + (j + 0.5) * fbpp;
            for (int i = 0; i < fW; i++) {
                double wx = x0 + (i + 0.5) * fbpp;
                Region r = world.regionAt(wx, wz);
                r.sampler.sample(wx, wz, tr);
                double h = tr[TerrainSource.BASE] + tr[TerrainSource.DETAIL];
                natural[j * fW + i] = (float) h;
                if (h < 0 && s.plateContinents) h = OceanRifts.mapGround(world, wx, wz, seaTop + h, rq) - seaTop;   // mid-ocean rifts
                else if (h >= 0 && world.mapBadlands(wx, wz, seaTop + h)) {                                      // badlands' mesas (WorldModel.mesas)
                    bad[j * fW + i] = true;
                    h = world.mapGround(wx, wz, seaTop + h) - seaTop;
                }
                // Glaciers and ice sheets on the relief, their surface instead of the ground (the user,
                // 2026-12-12: "glaciers should appear as part of the height map").
                double th = s.glaciers && r.iceEx != null ? GlacierIce.thicknessAt(world, wx, wz, iceCache) : 0;
                if (th > 0) { ice[j * fW + i] = (float) th; h = Math.max(0, h) + th * ys; }
                ground[j * fW + i] = (float) h;
                if (th > 0) continue;                                  // no lake water shown over the ice
                // Lakes whose floor is under the sea's level too (enclosed seas, WorldSettings.inlandSeaLakes):
                // left out, they showed as sea crossed by their rivers' links (the user, 2026-12-05).
                boolean deepLake = false;
                if (h <= -2) {
                    int ni = Math.max(0, Math.min(r.n - 1, (int) Math.round(r.toU(wx)))), nj = Math.max(0, Math.min(r.n - 1, (int) Math.round(r.toV(wz))));
                    deepLake = r.net.lakeId[r.netIndex(ni, nj)] >= 0;
                }
                // All of a lake's water, to its shore: with innerWaterLevel (BIOME_INSET blocks in) narrow
                // lakes along a river showed no water, and the river's links across them are left out
                // below, so the river had gaps (the user, 2026-12-05: "some sections of river are missing
                // in /resonic map (although they still exist in game)").
                if ((h > -2 || deepLake) && r.rasterizer.waterLevelInside(wx, wz, false, hollows, 0) != SealPass.NONE) paint(water, fW, i, j, LAKE, 255);
            }
        });
        if (TIMING) System.err.printf("  relief %.1f s%n", (System.nanoTime() - t0) / 1e9);
        if (progress != null) progress.update("Drawing the rivers", Double.NaN, null, null);
        // ---- rivers and their side channels, at their real widths ------------------
        int rx0 = Region.regionOfX(x0, s), rx1 = Region.regionOfX(x0 + W * bpp, s);
        int rz0 = Region.regionOfZ(z0, s), rz1 = Region.regionOfZ(z0 + W * bpp, s);
        double minQ = 1, creekQ = 1;
        float[] riverSpeed = new float[PN];             // River speed layer: each river's Edge.speed over its water, at the parameter grid
        for (int rz = rz0; rz <= rz1; rz++) {
            for (int rx = rx0; rx <= rx1; rx++) {
                Region r = world.region(rx, rz);
                RiverNetwork net = r.net;
                if (rx == Region.regionOfX(cx, s) && rz == Region.regionOfZ(cz, s)) { minQ = net.minDischarge; creekQ = net.widthDischarge; }
                double[] pt = new double[4];
                RiverNetwork.Edge e = new RiverNetwork.Edge();
                double nox = r.netOriginX(), noz = r.netOriginZ();
                for (int a = 0; a < net.w * net.h; a++) {
                    if (!net.hasEdge(a)) continue;
                    // Only links starting in the region itself: its window reaches r.apron nodes past the border, where the neighbour's
                    // own course of the same river (a little apart) was drawn too, two rivers in a braid (the user, 2026-12-06, seed
                    // -7574352630902412022 at 1317 322: "where there is only 1 river, 2 in a braid pattern are shown").
                    { int ai = a % net.w - r.apron, aj = a / net.w - r.apron; if (ai < 0 || aj < 0 || ai >= r.n || aj >= r.n) continue; }
                    // Links across a lake too: paint never covers the lake's own water (painted first, opaque), so they show only where the lake's water does not reach; leaving them out cut gaps in rivers through narrow lakes (the user, 2026-12-05).
                    double ax = nox + net.px[a], az = noz + net.pz[a];
                    if (ax < x0 - 64 || az < z0 - 64 || ax > x0 + W * bpp + 64 || az > z0 + W * bpp + 64) continue;
                    net.edge(a, e);
                    double spd = e.speed();
                    int steps = (int) Math.ceil(2 * e.arcLen / bpp) + 2;
                    double bx0 = Double.MAX_VALUE, bz0 = Double.MAX_VALUE, bx1 = -Double.MAX_VALUE, bz1 = -Double.MAX_VALUE;
                    for (int q = 0; q <= steps; q++) {
                        double t = (double) q / steps;
                        net.curvePoint(a, t, pt);
                        double hw = e.wa + (e.wb - e.wa) * t;
                        disc(water, W, (nox + pt[0] - x0) / bpp, (noz + pt[1] - z0) / bpp, hw / bpp);
                        // The cell under the centre line, so rivers narrower than a cell show too.
                        // (0.01: still water shows as a river, not as nothing)
                        if (hw < bpp * P) speedDisc(riverSpeed, PW, (nox + pt[0] - x0) / (bpp * P), (noz + pt[1] - z0) / (bpp * P), 0,
                            (float) Math.max(0.01, core.rivers.RiverRasterizer.currentAt(spd, 0, 0, hw)));
                        bx0 = Math.min(bx0, pt[0] - hw); bx1 = Math.max(bx1, pt[0] + hw);
                        bz0 = Math.min(bz0, pt[1] - hw); bz1 = Math.max(bz1, pt[1] + hw);
                    }
                    // How fast the water runs across the river (RiverRasterizer.currentAt): in bends the
                    // outer side faster (the user, 2026-12-10: "river speed doesnt seem to change from its
                    // left to its right side during curves"). Every parameter cell whose centre is in the water.
                    double cb = bpp * P;
                    int ci0 = Math.max(0, (int) Math.floor((nox + bx0 - x0) / cb)), ci1 = Math.min(PW - 1, (int) Math.floor((nox + bx1 - x0) / cb));
                    int cj0 = Math.max(0, (int) Math.floor((noz + bz0 - z0) / cb)), cj1 = Math.min(PW - 1, (int) Math.floor((noz + bz1 - z0) / cb));
                    for (int cj = cj0; cj <= cj1; cj++)
                        for (int ci = ci0; ci <= ci1; ci++) {
                            double lx = x0 + (ci + 0.5) * cb - nox, lz = z0 + (cj + 0.5) * cb - noz;
                            double d = e.project(lx, lz), hw = e.wa + (e.wb - e.wa) * e.projT;
                            if (d > hw) continue;
                            float v = (float) Math.max(0.01, core.rivers.RiverRasterizer.currentAt(spd, e.projSide * e.projBend, d / Math.max(1e-6, hw), hw));
                            int k = cj * PW + ci;
                            if (v > riverSpeed[k]) riverSpeed[k] = v;
                        }
                }
                for (int q = 0; q < net.sidePieces(); q++) {
                    double[] c = net.sidePiecePoints(q);
                    { int ai = (int) Math.floor(c[0] / r.cell) - r.apron, aj = (int) Math.floor(c[1] / r.cell) - r.apron; if (ai < 0 || aj < 0 || ai >= r.n || aj >= r.n) continue; }
                    double hw = net.sideHalfWidth(q);
                    for (int p = 0; p + 3 < c.length; p += 2) {
                        double len = Math.hypot(c[p + 2] - c[p], c[p + 3] - c[p + 1]);
                        int steps = (int) Math.ceil(2 * len / bpp) + 1;
                        for (int k = 0; k <= steps; k++) {
                            double t = (double) k / steps;
                            double px = c[p] + (c[p + 2] - c[p]) * t, pz = c[p + 1] + (c[p + 3] - c[p + 1]) * t;
                            disc(water, W, (nox + px - x0) / bpp, (noz + pz - z0) / bpp, hw / bpp);
                        }
                    }
                }
            }
        }

        for (int k = 0; k < W * W; k++) if (ice[k] > 0) water[4 * k + 3] = 0;   // rivers run under the ice
        if (TIMING) System.err.printf("  rivers %.1f s%n", (System.nanoTime() - t0) / 1e9);
        capMesas(ground, natural, ice, bad, water, W, bpp);
        double top = s.heightCapBase * Math.max(0.25, s.mountainHeight);   // where the white peaks are
        byte[] relief = new byte[3 * W * W];
        for (int j = 0; j < W; j++) {
            for (int i = 0; i < W; i++) {
                int k = j * W + i;
                double h = ground[k];
                int col = ice[k] > 0 ? iceColor(ice[k]) : reliefColor(h / ys, top);
                if (h >= 0) {
                    double dx = (ground[j * W + Math.min(W - 1, i + 1)] - ground[j * W + Math.max(0, i - 1)]) / (2.0 * bpp);
                    double dz = (ground[Math.min(W - 1, j + 1) * W + i] - ground[Math.max(0, j - 1) * W + i]) / (2.0 * bpp);
                    col = shade(col, hillShade(dx, dz));
                }
                relief[3 * k] = (byte) (col >> 16);
                relief[3 * k + 1] = (byte) (col >> 8);
                relief[3 * k + 2] = (byte) col;
            }
        }
        if (progress != null) progress.update("Working out every parameter (0 %)", 0, reliefPreview(relief, water, W), "Relief, rivers and lakes (the parameters are still being worked out)");
        java.util.concurrent.atomic.AtomicInteger rowsDone = new java.util.concurrent.atomic.AtomicInteger();
        // ---- parameters, every P relief pixels ---------------------------------------
        List<Layer> layers = new ArrayList<>();
        Layer elev = add(layers, new Layer("elev", "Land", "Ground height", "y", 0, "elev", false,
            "Natural ground height before rivers cut their valleys (y of the top block), or the top of the ice where glaciers and ice sheets lie. The relief map below is drawn from it.", PN));
        Layer cont = add(layers, new Layer("cont", "Land", "Continentalness", "", 2, "div", false,
            "Land and sea: below 0 is sea, 0 the coast, about 1 the middle of a landmass. Decides where coasts are; the land rises inland.", PN).mid(0));
        Layer uplift = add(layers, new Layer("uplift", "Land", "Uplift", "", 2, "seq", true,
            "How hard the ground is pushed up: about 0.05 in lowlands, 1 and more along mountain ranges. Erosion then carves valleys into it; high uplift becomes mountains.", PN));
        Layer plateau = add(layers, new Layer("plateau", "Land", "Plateau", "", 2, "seq", true,
            "Plateaus as the terrain has them (1): land at least 20 above the sea with a fairly flat top, standing 14 or more over the lowland within 16 nodes, and the land just round it. Includes the cliff-coast plateaus and the terraced uplands.", PN));
        Layer cliffL = add(layers, new Layer("cliff", "Land", "Cliff coasts", "", 2, "seq", false,
            "Coast character: 1 cliff (the land behind stands high as a plateau and ends at the sea in a face, stony shore biome), 0 beach. Regional, a little more on headlands and hard rock. Big rivers cut canyons through the plateau, small streams fall off the cliff as waterfalls.", PN));
        Layer steep = add(layers, new Layer("steep", "Land", "Steepness", "blocks", 1, "seq", true,
            "Largest height difference to a neighbouring 16-block node, in blocks. Steeper ground gets rockier biomes (erosion) and more detail.", PN));
        Layer rugged = add(layers, new Layer("rugged", "Land", "Ruggedness", "", 2, "seq", true,
            "How much small-scale roughness, and overhangs, the ground gets (0 smooth, 1 rugged); calm near water and sea level.", PN));
        // The ice age's glaciers and the valleys they carved (Glaciers).
        Layer iceL = add(layers, new Layer("ice", "Glaciers", "Ice-age glaciers", "", 1, "seq", true,
            "Where glaciers flowed in the ice age, and how much ice (log10 of the ice flow): snow piled up above the ice age's snowline, flowed down the valleys and melted below it. They ground the river valleys into wide U shapes with steep sides; where each began it scooped a bowl (a cirque) into the mountain.", PN));
        Layer iceCutL = add(layers, new Layer("icecut", "Glaciers", "Glacial carving", "blocks", 0, "seq", true,
            "How deep the ice-age glaciers cut into the ground, in blocks: deepest in mountain valleys under big glaciers (at most half the valley's own depth), a light scour in low country. Side valleys cut less end high on the main valley's walls (hanging valleys, often with waterfalls); hollows they left hold lakes. Where a glacier still carried ice at a mountainous coast it cut below the sea: a fjord, up to about 90 nodes inland.", PN));
        Layer glacL = !s.glaciers ? null : add(layers, new Layer("glacier", "Glaciers", "Glaciers today", "blocks", 0, "seq", true,
            "How thick today's ice is, in blocks. Valley glaciers: rivers of ice filling the valleys of the coldest mountains, each melted back its own way from the farthest it reached (recessional moraines mark where it paused, near today's ice), with cirques at their heads; a rare one still reaches the sea and breaks into icebergs. Ice sheets: on polar land a dome of ice up to 100 blocks thick with peaks standing out of it, ice shelves off its colder coasts. Rivers run on under the ice. None on active volcanoes.", PN));
        iceL.hideZero = iceCutL.hideZero = true;
        if (glacL != null) glacL.hideZero = true;
        // Plate worlds only: the plates, their boundaries and the volcanoes (TECTONICS-PLAN.md).
        boolean plates = s.plateContinents;
        Layer plateL = !plates ? null : add(layers, new Layer("plate", "Plates", "Plates", "", 0, "cat", false,
            "Each tectonic plate in its own colour, with the way it moves (a compass direction) and how much of what the map shows of it is continental crust. "
            + "Continents ride on the plates; where two meet, their boundary shapes the land.", PN));
        Layer boundL = !plates ? null : add(layers, new Layer("pbound", "Plates", "Boundaries", "", 0, "cat", false,
            "The nearest plate boundary, within " + PLATE_BAND + " nodes (" + PLATE_BAND * 16 + " blocks at xz scale 1): "
            + "collision (two continents pushed together: high ranges, the continents joined), subduction (ocean crust going under: "
            + "a trench at sea, a volcanic range on the side above), spreading (plates moving apart: a rift on land, a ridge at sea) "
            + "or transform (plates sliding past each other).", PN));
        Layer convL = !plates ? null : add(layers, new Layer("pconv", "Plates", "Convergence", "", 2, "div", false,
            "How fast the two plates at the nearest boundary close (+, pushed together) or open (-, pulled apart), about -2 .. 2. "
            + "Fades out away from the boundary.", PN).mid(0));
        Layer volcL = !plates ? null : add(layers, new Layer("volc", "Plates", "Volcanoes", "", 0, "cat", false,
            "Volcanoes by kind, over the ground they build: cinder cone fields, stratovolcanoes, shield volcanoes and calderas (with the slope round them). "
            + "Active ones (bright) have a lava lake in the crater and lava flows down their flanks (active calderas: an erupting "
            + "cinder cone on the floor); the others are dormant or extinct, older ones lower and more worn. /resonic volcanoes lists the nearest.", PN));
        // The user, 2026-12-05: meteor impacts, "show them on the map".
        Layer impL = !plates ? null : add(layers, new Layer("impact", "Plates", "Impact craters", "", 0, "cat", false,
            "Meteorite impact craters, over the crater and its rim, by what the meteorite was: stony (ordinary chondrites, the most), "
            + "carbonaceous, achondrite, iron and stony-iron (their age: Impact age). "
            + "Iron and stony-iron meteorites leave the most metal under the floor; large craters also hold copper, gold and a few diamonds. "
            + "/resonic impacts lists the nearest.", PN));
        Layer impAgeL = !plates ? null : add(layers, new Layer("iage", "Plates", "Impact age", "", 2, "seq", false,
            "How old each impact crater is, 0 to 1, over the crater: 0 fresh (bare rock and ejecta, deep, a sharp rim), 1 old "
            + "(shallow, its rim worn down, grown over).", PN).range(0, 1));
        // The user, 2026-12-04: "show the age of a volcano on the map".
        Layer volcAgeL = !plates ? null : add(layers, new Layer("vage", "Plates", "Volcano age", "", 2, "seq", false,
            "How old each volcano is, 0 to 1, over the ground it builds: under 0.05 active, 0.15 to 0.5 dormant, "
            + "0.5 to 1 extinct. The older, the lower and more worn, and the greener.", PN).range(0, 1));
        Layer tsea = add(layers, new Layer("tsea", "Climate", "Temperature at sea level", "", 2, "div", false,
            "Each landmass's climate theme (latitude and chance), -1 polar to +1 tropical, before altitude cools it.", PN).mid(0));
        Layer humid = add(layers, new Layer("humid", "Climate", "Humidity", "", 2, "wet", false,
            "Rain from the wind off the sea, falling with distance inland and behind mountains (rain shadow): 0 dry, 1 wet. Feeds wetness and the biome humidity.", PN));
        Layer blendL = add(layers, new Layer("blend", "Climate", "Biome blend", "blocks", 1, "seq", false,
            "How far biomes reach into each other at their borders, in blobs: 0 a sharp line, up to the world's biome blend setting. Varies by region.", PN));
        Layer wet = add(layers, new Layer("wet", "Water", "Wetness", "", 2, "wet", true,
            "Water left after evaporation (rain from humidity, much more evaporation where it is hot), over the land's average: 0 nothing runs off, 1 average, 2-3 very wet. Sets how many creeks start and how many lakes form.", PN));
        Layer evap = add(layers, new Layer("evap", "Water", "Lake evaporation", "", 2, "seq", true,
            "What open water loses beyond the rain falling on it. A lake whose inflow cannot make up for this over its whole area stays a dry hollow (0: lakes always fill).", PN));
        Layer drain = add(layers, new Layer("drain", "Water", "Drainage", "log10", 2, "seq", true,
            "How much water flows through here (log10 of the catchment, weighted by wetness). A creek appears from the marked value; rivers widen as it grows.", PN));
        // The user, 2026-12-10: "add the speed of rivers to /resonic map".
        Layer speedL = add(layers, new Layer("rspeed", "Water", "River speed", "", 2, "seq", false,
            "How fast the water runs, 0 to 1, as in real rivers: faster the steeper the river (over a few hundred blocks) and the deeper it is "
            + "(full on a slope of 1 block in 16 at 3 blocks deep), fastest where it is deepest, slowing to a third of that at the banks. "
            + "In bends the deep, fast water lies towards the outer bank, so the outer side runs faster than the inner one, and sharp bends slow the water by up to a quarter. "
            + "Shapes the river bed: pools on the outer side of bends, flat shallow beds on fast straight stretches. "
            + "Only rivers a few map cells wide show the difference across.", PN).range(0, 1));
        speedL.hideZero = true;
        System.arraycopy(riverSpeed, 0, speedL.v, 0, PN);
        Layer basin = add(layers, new Layer("basin", "Water", "River basins", "", 0, "cat", true,
            "The land draining into one river, each in its own colour: on every island the 5 largest basins (by area, even of "
            + "small rivers) and the basins of the 10 rivers with the most water at their mouth. The rest is left uncoloured. "
            + "\"Creeks worth\": the water at the river's mouth, counted in average creeks (all the rain over the basin, as a "
            + "creek would carry it). It is more than the creeks you can see, because the rain on the slopes between them "
            + "reaches the river without forming one. \"Start\": how many creeks begin inside the basin.", PN));
        Layer deltaKind = add(layers, new Layer("delta", "Deltas", "Delta type", "", 0, "cat", false,
            "The deltas as built: their land and the water just off it, coloured by what shaped them: "
            + "river-dominated (long fingers, bird's foot), wave-dominated (smooth rounded front, beaches), tide-dominated "
            + "(funnel with islands and mudflats along the flow), or mixed (no share of half or more). Not where a lake has covered one.", PN));
        Layer deltaRiver = add(layers, new Layer("driver", "Deltas", "River share", "", 2, "seq", false,
            "The river's share of what shapes the delta: the water at the mouth (log scale, 2 creeks 0, 300 creeks 1) over the sum of the three.", PN));
        Layer deltaWave = add(layers, new Layer("dwave", "Deltas", "Wave share", "", 2, "seq", false,
            "The waves' share: how open the sea is in front of the mouth, plus wind blowing onshore over open water.", PN));
        Layer deltaTide = add(layers, new Layer("dtide", "Deltas", "Tide share", "", 2, "seq", false,
            "The tides' share: a regional tidal range, raised where the mouth is sheltered in a bay (bays funnel the tide).", PN));
        Layer carve = add(layers, new Layer("carve", "Valleys", "Carve size", "", 2, "seq", true,
            "How far river valleys reach into the land: 0.1 a narrow gorge, 1 a wide valley reaching 48 blocks from the water.", PN));
        Layer straight = add(layers, new Layer("straight", "Valleys", "Straightness", "", 2, "seq", true,
            "Shape of valley walls: 0.1 S-shaped (flat floor, steep wall, rounded top), 1 a straight cut.", PN));
        Layer vtemp = add(layers, new Layer("vtemp", "Biome table", "Temperature", "", 2, "div", false,
            "Vanilla's temperature, after altitude cooling: the band picks frozen, cool, temperate, warm or hot biomes (the hot band is desert and badlands).", PN).mid(0)
            .ticks(new double[] {-0.45, -0.15, 0.2, 0.55}, new String[] {"frozen | cool", "cool | temperate", "temperate | warm", "warm | hot"}));
        Layer vhum = add(layers, new Layer("vhum", "Biome table", "Humidity", "", 2, "wet", false,
            "Vanilla's humidity: the humidity above plus patches, cut into five bins (arid to soaked) that pick e.g. plains, forest, birch, dark forest.", PN)
            .ticks(new double[] {-0.35, -0.1, 0.1, 0.3}, new String[] {"bin 0 | 1", "bin 1 | 2", "bin 2 | 3", "bin 3 | 4"}));
        Layer vcont = add(layers, new Layer("vcont", "Biome table", "Continentalness", "", 2, "div", false,
            "Vanilla's continentalness: deep ocean, ocean, coast, then near, mid and far inland.", PN).mid(-0.11)
            .ticks(new double[] {-0.455, -0.19, -0.11, 0.03, 0.3}, new String[] {"deep ocean | ocean", "ocean | coast", "coast | near inland", "near | mid", "mid | far"}));
        Layer veros = add(layers, new Layer("veros", "Biome table", "Erosion", "", 2, "seq", false,
            "Vanilla's erosion: what kind of land (0-1 mountains, 2 plateaus, 3-4 ordinary land, 5 windswept, 6 swamps), chosen here by altitude and steepness.", PN)
            .ticks(new double[] {-0.78, -0.375, -0.2225, 0.05, 0.45, 0.55}, new String[] {"0 | 1", "1 | 2", "2 | 3", "3 | 4", "4 | 5", "5 | 6"}));
        Layer vweird = add(layers, new Layer("vweird", "Biome table", "Weirdness", "", 2, "div", false,
            "Vanilla's weirdness: its size picks the altitude slice (valley, low, mid, high, peaks); its sign picks the normal (minus) or variant (plus) biome of a pair.", PN).mid(0)
            .ticks(new double[] {-0.4, -0.05, 0.05, 0.4}, new String[] {"high | mid", "low | valley", "valley | low", "mid | high"}));
        Layer biome = biomes == null ? null : add(layers, new Layer("biome", "Biome table", "Biome", "", 0, "cat", false,
            "The surface biome vanilla's table picks from the five values above.", PN));
        Map<String, Integer> biomeIds = new LinkedHashMap<>();

        boolean[] sea = new boolean[PN];
        Map<Long, RegionLayout> layouts = new java.util.concurrent.ConcurrentHashMap<>();
        Map<Long, int[]> mouthsOf = new java.util.concurrent.ConcurrentHashMap<>();
        Map<Long, java.util.BitSet> shownOf = new java.util.concurrent.ConcurrentHashMap<>();
        Map<Long, int[]> headsOf = new java.util.concurrent.ConcurrentHashMap<>();
        long[] basinKey = new long[PN];
        Map<Long, double[]> basinQ = new java.util.concurrent.ConcurrentHashMap<>();   // basin -> {discharge at its mouth, mouth x, z}
        // Basins crossing region borders (plate worlds: a river runs on into the next
        // region's network): each region's part ends at its network's edge; it is joined
        // to the basin it flows on into, up to the map's own regions (the user,
        // 2026-12-03: "river basins dont spread to other regions in the /resonic map").
        Map<Long, Object[]> termOf = new java.util.concurrent.ConcurrentHashMap<>();    // local basin -> {terminal Region, terminal mouth}
        Map<Long, Region> regionOf = new java.util.concurrent.ConcurrentHashMap<>();
        final int mapRx0 = Region.regionOfX(x0, s), mapRx1 = Region.regionOfX(x0 + (double) W * bpp, s);
        final int mapRz0 = Region.regionOfZ(z0, s), mapRz1 = Region.regionOfZ(z0 + (double) W * bpp, s);
        String[] biomeNames = biome == null ? null : new String[PN];
        byte[] deltaHere = new byte[PN];                // the delta's land or water zone, not drowned in a lake
        // Rows on the map's threads (see html); each pixel writes only its own entries.
        java.util.stream.IntStream.range(0, PW).parallel().forEach(pj -> {
            double[] ts = new double[3];
            Plates.Sample rq = new Plates.Sample();
            double wz = z0 + (pj + 0.5) * P * fbpp;
            for (int pi = 0; pi < PW; pi++) {
                double wx = x0 + (pi + 0.5) * P * fbpp;
                int k = pj * PW + pi;
                Region r = world.regionAt(wx, wz);
                double u = r.toU(wx), v = r.toV(wz), lx = wx - r.originX, lz = wz - r.originZ;
                r.sampler.sample(wx, wz, ts);
                double h = ts[TerrainSource.BASE] + ts[TerrainSource.DETAIL];
                sea[k] = h < 0;
                elev.v[k] = (float) world.mapGround(wx, wz, seaTop + h);   // badlands' mesas (WorldModel.mesas)
                // ... down to rivers, lakes and the badlands' edge as on the relief (capMesas).
                int gi = Math.min(fW - 1, pi * P + P / 2), gj = Math.min(fW - 1, pj * P + P / 2), gk = gj * fW + gi;
                if (ice[gk] <= 0 && ground[gk] < elev.v[k] - seaTop) elev.v[k] = (float) Math.max(seaTop + h, seaTop + ground[gk]);
                // Mid-ocean rifts (OceanRifts: cut into the blocks, not the regions' ground).
                if (sea[k] && s.plateContinents) elev.v[k] = (float) OceanRifts.mapGround(world, wx, wz, seaTop + h, rq);
                double c = r.bilinear(r.cont, u, v, -1.5f);
                cont.v[k] = (float) c;
                double iceTh = s.glaciers && r.iceEx != null ? GlacierIce.thicknessAt(world, wx, wz) : 0;
                if (iceTh > 0) elev.v[k] = (float) (Math.max(elev.v[k], seaTop) + iceTh);   // the ice's surface
                final Region rr = r;
                RegionLayout lay = layouts.computeIfAbsent(((long) r.rx << 32) ^ (r.rz & 0xffffffffL), key -> world.layoutOf(rr.rx, rr.rz));
                double li = lx / r.cell, lj = lz / r.cell;                       // the layout's node coordinates (node i's centre at i + 0.5)
                uplift.v[k] = (float) (c > 0 ? lay.uplift(li, lj, c) : 0);
                plateau.v[k] = (float) r.bilinear(r.plateauField(), u, v, 0f);
                cliffL.v[k] = r.coast == null ? 0f : (float) r.bilinear(r.coast.cliff, u, v, 0f);
                steep.v[k] = (float) (r.bilinear(r.relief, u, v, 0f) / ys);
                rugged.v[k] = (float) ts[TerrainSource.RUGGEDNESS];
                if (r.iceFlow != null && c > 0) {
                    iceL.v[k] = (float) Math.log10(1 + r.bilinear(r.iceFlow, u, v, 0f));
                    iceCutL.v[k] = (float) (r.bilinear(r.iceCut, u, v, 0f) * ys);
                }
                if (glacL != null && c > 0) glacL.v[k] = (float) iceTh;
                tsea.v[k] = (float) r.temperature(u, v);
                humid.v[k] = (float) r.bilinear(r.humid, u, v, 0.7f);
                blendL.v[k] = (float) world.biomeBlendAt(wx, wz);
                wet.v[k] = (float) r.net.wetnessAt(lx, lz);
                int ni = Math.max(0, Math.min(r.n - 1, (int) Math.round(u))), nj = Math.max(0, Math.min(r.n - 1, (int) Math.round(v)));
                evap.v[k] = r.net.evaporation == null ? 0f : r.apron == 0 ? (float) r.bilinear(r.net.evaporation, u, v, 0f) : r.net.evaporation[r.netIndex(ni, nj)];
                drain.v[k] = (float) Math.log10(Math.max(1.0, r.net.flow.discharge[r.netIndex(ni, nj)]));
                int dk = r.deltaAt(u, v);
                if (dk == 0) dk = r.deltaZoneAt(u, v, wx, wz);
                if (dk != 0 && r.net.lakeId[r.netIndex(ni, nj)] < 0) deltaHere[k] = (byte) dk;
                long rk = ((long) r.rx << 32) ^ (r.rz & 0xffffffffL);
                int[] mouths = mouthsOf.computeIfAbsent(rk, key -> mouths(rr.net));
                java.util.BitSet shown = shownOf.computeIfAbsent(rk, key -> shownBasins(rr.net, mouths, rr.net.w));
                int mouth0 = mouths[r.netIndex(ni, nj)];
                Region tr = r;
                int mouth = mouth0;
                if (mouth0 >= 0) {
                    long lk = basinKey(r, mouth0);
                    regionOf.putIfAbsent(((long) r.rx << 32) ^ (r.rz & 0xffffffffL), r);
                    Object[] t = termOf.computeIfAbsent(lk, key -> terminal(world, rr, mouth0, mouthsOf, mapRx0, mapRx1, mapRz0, mapRz1));
                    tr = (Region) t[0];
                    mouth = (Integer) t[1];
                }
                final Region ft = tr;
                long tk = ((long) tr.rx << 32) ^ (tr.rz & 0xffffffffL);
                java.util.BitSet tshown = tr == r ? shown : shownOf.computeIfAbsent(tk, key -> shownBasins(ft.net, mouthsOf.computeIfAbsent(key, q -> mouths(ft.net)), ft.net.w));
                if (mouth >= 0 && tshown.get(mouth)) {
                    long bk = basinKey(tr, mouth);
                    basinKey[k] = bk;
                    basinQ.putIfAbsent(bk, new double[] {tr.net.flow.discharge[mouth], tr.netOriginX() + tr.net.px[mouth], tr.netOriginZ() + tr.net.pz[mouth], 0});
                } else basinKey[k] = -1;
                carve.v[k] = (float) r.rasterizer.valleyCarveSize(wx, wz);
                straight.v[k] = (float) r.rasterizer.valleyStraightness(wx, wz);
                // On the 4-block grid the game picks biomes on, so the biome layer
                // can take the same climate (it was asked for twice: the slowest
                // part of the map, about 0.1 ms each).
                int bx = ((int) Math.floor(wx) >> 2) << 2, bz = ((int) Math.floor(wz) >> 2) << 2;
                WorldModel.ClimateSample cs = world.climate(bx, bz);
                vtemp.v[k] = (float) cs.temperature;
                vhum.v[k] = (float) cs.humidity;
                vcont.v[k] = (float) cs.continentalness;
                veros.v[k] = (float) cs.erosion;
                vweird.v[k] = (float) cs.weirdness;
                if (biomeNames != null) biomeNames[k] = biomes.biomeOf(cs, bx, bz);
            }
            int rd = rowsDone.incrementAndGet();
            if (progress != null) progress.update("Working out every parameter (" + (100 * rd / PW) + " %)", (double) rd / PW, null, null);
        });
        if (progress != null) progress.update("River basins, deltas" + (s.plateContinents ? ", plates and volcanoes" : ""), Double.NaN, null, null);
        // Biome numbers in map order (the same map gives the same numbers).
        if (biome != null) {
            for (int k = 0; k < PN; k++) {
                Integer id = biomeIds.get(biomeNames[k]);
                if (id == null) {
                    id = biomeIds.size() < 255 ? biomeIds.size() : 254;
                    biomeIds.putIfAbsent(biomeNames[k], id);
                }
                biome.v[k] = id;
            }
        }
        if (TIMING) System.err.printf("  parameters %.1f s%n", (System.nanoTime() - t0) / 1e9);
        // Creeks starting in each basin: summed over its parts in every region.
        for (Map.Entry<Long, Object[]> e : termOf.entrySet()) {
            long lk = e.getKey();
            Region lr = regionOf.get(((long) (short) (lk >>> 48) << 32) ^ (((long) (short) (lk >>> 32)) & 0xffffffffL));
            Region tr = (Region) e.getValue()[0];
            int tm = (Integer) e.getValue()[1];
            double[] q = tm < 0 ? null : basinQ.get(basinKey(tr, tm));
            if (lr == null || q == null) continue;
            long rk2 = ((long) lr.rx << 32) ^ (lr.rz & 0xffffffffL);
            int[] heads = headsOf.computeIfAbsent(rk2, key -> creekHeads(lr.net, mouthsOf.get(key)));
            q[3] += heads[(int) (lk & 0xffffffffL)];
        }
        // River basins (shownBasins picks them per island): values 1 .. by the
        // water at their mouth, largest first; at most 254 on one map.
        List<Map.Entry<Long, double[]>> big = new ArrayList<>(basinQ.entrySet());
        big.sort((p, q) -> Double.compare(q.getValue()[0], p.getValue()[0]));
        Map<Long, Integer> basinId = new HashMap<>();
        basin.cats = new ArrayList<>(List.of("none"));
        basin.catColors = new ArrayList<>(List.of("#000000"));
        for (Map.Entry<Long, double[]> e : big) {
            if (basinId.size() >= 254) break;
            int id = basinId.size() + 1;
            basinId.put(e.getKey(), id);
            double creeks = e.getValue()[0] / creekQ;
            // (No mouth position: it made the legend too wide to read, the user.)
            // Two numbers: the water at the mouth in creeks' worth (a volume:
            // rain over the whole basin, as a creek carries it, so it is no
            // count of the creeks drawn: those start where enough water has
            // gathered, and the rain on the slopes between them reaches the
            // river without one) and the creeks that start in the basin. (The
            // user counted the creeks and they did not add up to the first.)
            // Short (the user: "write 91c instead of 91 creeks"): water, then creeks starting.
            // Parts split by "|": the page shows one row each in the readout (the
            // user: one line was too wide there), commas in the legend.
            basin.cats.add(String.format(Locale.ROOT, creeks < 10 ? "River %d|%.1f creeks worth|%d creek starts" : "River %d|%.0f creeks worth|%d creek starts",
                id, creeks, (int) e.getValue()[3]));
            // Hues a golden angle apart, alternating lightness, so neighbours differ.
            java.awt.Color c = java.awt.Color.getHSBColor((float) ((id * 0.381966) % 1.0), 0.55f, id % 2 == 0 ? 0.75f : 0.95f);
            basin.catColors.add(String.format("#%06x", c.getRGB() & 0xffffff));
        }
        // -1: none. (Keys of regions with a negative x are negative too: "< 0" here left every basin west of region 0 uncoloured.)
        for (int k = 0; k < PN; k++) basin.v[k] = basinKey[k] == -1 ? 0 : basinId.getOrDefault(basinKey[k], 0);

        // Deltas where they are (the user, 2026-12-04: "resonic map is showing deltas expanding a
        // lot over stuff, but those regions arent deltas ... is just a lake"): the delta's own land
        // and its water zone (Region.deltaAt, deltaZoneAt), not where a lake covers it, each pixel
        // taking the kind and shares of the nearest built delta. Until then a disc of up to
        // DELTA_DISC_MAX blocks round every mouth of DELTA_MIN_CREEKS+ creeks, built or only scored,
        // and mouths into enclosed seas, now lakes, too.
        deltaKind.cats = new ArrayList<>(List.of("none", "river-dominated", "wave-dominated", "tide-dominated", "mixed"));
        deltaKind.catColors = new ArrayList<>(List.of("#000000", "#2f9e44", "#1c7ed6", "#ae3ec9", "#f08c00"));
        deltaKind.hideZero = deltaRiver.hideZero = deltaWave.hideZero = deltaTide.hideZero = true;
        List<Deltas.Built> built = new ArrayList<>();
        for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) built.addAll(world.region(rx, rz).deltas);   // the map's own regions only: others would be made
        for (int pj = 0; pj < PW; pj++) {
            for (int pi = 0; pi < PW; pi++) {
                int k = pj * PW + pi;
                if (deltaHere[k] == 0) continue;
                double wx = x0 + (pi + 0.5) * P * bpp, wz = z0 + (pj + 0.5) * P * bpp, best = Double.MAX_VALUE;
                DeltaScore d = null;
                for (Deltas.Built b : built) {
                    double dd = Math.hypot(wx - b.x(), wz - b.z());
                    if (dd < best) { best = dd; d = b.score(); }
                }
                deltaKind.v[k] = d != null ? d.kind() : deltaHere[k];
                // (at least a hair above 0: 0 shows as nothing)
                deltaRiver.v[k] = (float) Math.max(0.005, d == null ? 0 : d.riverShare);
                deltaWave.v[k] = (float) Math.max(0.005, d == null ? 0 : d.waveShare);
                deltaTide.v[k] = (float) Math.max(0.005, d == null ? 0 : d.tideShare);
            }
        }
        if (TIMING) System.err.printf("  deltas %.1f s%n", (System.nanoTime() - t0) / 1e9);
        if (plates) plateLayers(world, x0, z0, bpp, PW, plateL, boundL, convL, volcL, volcAgeL, impL, impAgeL);
        double nan = Double.NaN;
        elev.fit(nan, nan, sea);
        cont.fit(-1.5, nan, sea);
        uplift.fit(0, nan, sea);
        plateau.range(0, 1);
        cliffL.range(0, 1);
        steep.fit(0, nan, sea);
        rugged.range(0, 1);
        iceL.range(0, 4);
        iceCutL.fit(0, nan, sea);
        if (glacL != null) glacL.range(0, 100);
        tsea.range(-1.2, 1.2);
        humid.range(0, 1);
        blendL.range(0, Math.max(1, s.biomeBlend));
        wet.fit(0, nan, sea);
        evap.fit(nan, nan, sea);                 // from the data: it never reaches 0 (RegionGenerator.lakeEvaporation)
        drain.fit(0, nan, sea);
        drain.ticks(new double[] {Math.log10(minQ)}, new String[] {"creeks start"});
        carve.range(0.1, 1);
        straight.range(0.1, 1);
        vtemp.range(-1, 1);
        vhum.range(-1, 1);
        vcont.range(-1.2, 1);
        veros.range(-1, 1);
        vweird.range(-1, 1);
        if (biome != null) biome.range(0, 255);
        basin.range(0, 255);
        deltaKind.range(0, 255);
        deltaRiver.range(0, 1);
        deltaWave.range(0, 1);
        deltaTide.range(0, 1);

        if (TIMING) System.err.printf("  plates %.1f s%n", (System.nanoTime() - t0) / 1e9);
        if (progress != null) progress.update("Encoding the pictures", Double.NaN, null, null);
        // ---- the page ------------------------------------------------------------------
        // The pictures, encoded at the same time (PNG encoding was most of the
        // map's time once the rest ran on all cores).
        final int fPW = PW;
        String[] pngs = new String[layers.size() + 2];
        java.util.stream.IntStream.range(0, pngs.length).parallel().forEach(q -> {
            if (q == layers.size()) { pngs[q] = Base64.getEncoder().encodeToString(png(fW, fW, 3, relief)); return; }
            if (q == layers.size() + 1) { pngs[q] = Base64.getEncoder().encodeToString(png(fW, fW, 4, water)); return; }
            Layer l = layers.get(q);
            byte[] px = new byte[fPW * fPW];
            for (int k = 0; k < px.length; k++) {
                double t = l.cmap.equals("cat") ? l.v[k] : (l.v[k] - l.min) / (l.max - l.min) * 255.0;
                px[k] = (byte) (int) Math.max(0, Math.min(255, Math.round(t)));
            }
            pngs[q] = Base64.getEncoder().encodeToString(png(fPW, fPW, 1, px));
        });
        StringBuilder js = new StringBuilder(1 << 20);
        js.append('{');
        str(js, "title", title).append(',');
        str(js, "seed", Long.toString(world.seed)).append(',');
        // Wind here: the direction it blows towards, as a compass bearing (+z is south).
        double wa = RegionLayout.windAngle(world.seed, Region.regionOfX(cx, s), Region.regionOfZ(cz, s));
        int bearing = (int) Math.round(Math.toDegrees(Math.atan2(Math.cos(wa), -Math.sin(wa))) + 360) % 360;
        String compass = new String[] {"N", "NE", "E", "SE", "S", "SW", "W", "NW"}[(int) Math.round(bearing / 45.0) % 8];
        str(js, "settings", String.format(Locale.ROOT, "%s, xz scale %s, y scale %s, biome blend up to %s blocks, cliff coasts %s %% about %s blocks high, wind blowing towards %s (%d°)",
            s.plateContinents ? "plates" : new String[] {"continents", "one island per region", "archipelagos"}[Math.max(0, Math.min(2, s.landType))],
            trim(s.xzScale), trim(s.yScale), trim(s.biomeBlend), trim(100 * s.cliffShare), trim(s.cliffHeight * s.yScale), compass, bearing)).append(',');
        num(js, "x0", x0).append(',');
        num(js, "z0", z0).append(',');
        num(js, "bpp", bpp).append(',');
        num(js, "w", W).append(',');
        num(js, "pw", PW).append(',');
        num(js, "p", P).append(',');
        num(js, "cx", cx).append(',');
        num(js, "cz", cz).append(',');
        num(js, "radius", radius).append(',');
        num(js, "seaTop", seaTop).append(',');
        // Region grid (debug outlines): region rx spans rx0 + rx*rsize .. + rsize in x (likewise z).
        dbl(js, "rx0", Region.originOfX(0, s)).append(',');
        dbl(js, "rz0", Region.originOfZ(0, s)).append(',');
        dbl(js, "rsize", s.regionSize()).append(',');
        // For the Ground height layer's colours (ParamMapPage elevColor): y scale and peak height (base blocks).
        dbl(js, "ys", ys).append(',');
        dbl(js, "top", top).append(',');
        js.append("\"hollows\":").append(hollows).append(',');
        str(js, "made", String.format(Locale.ROOT, "%.1f s", (System.nanoTime() - t0) / 1e9)).append(',');
        str(js, "relief", "data:image/png;base64," + pngs[layers.size()]).append(',');
        str(js, "water", "data:image/png;base64," + pngs[layers.size() + 1]).append(',');
        js.append("\"biomes\":[");
        int bi = 0;
        for (String name : biomeIds.keySet()) js.append(bi++ > 0 ? "," : "").append(quote(name));
        js.append("],\"layers\":[");
        for (int q = 0; q < layers.size(); q++) {
            Layer l = layers.get(q);
            if (q > 0) js.append(',');
            js.append('{');
            str(js, "key", l.key).append(',');
            str(js, "group", l.group).append(',');
            str(js, "name", l.name).append(',');
            str(js, "unit", l.unit).append(',');
            str(js, "cmap", l.cmap).append(',');
            str(js, "desc", l.desc).append(',');
            num(js, "decimals", l.decimals).append(',');
            js.append("\"landOnly\":").append(l.landOnly).append(',');
            if (l.hideZero) js.append("\"hideZero\":true,");
            if (l.tableOnly) js.append("\"tableOnly\":true,");
            dbl(js, "min", l.min).append(',');
            dbl(js, "max", l.max).append(',');
            if (!Double.isNaN(l.mid)) dbl(js, "mid", l.mid).append(',');
            js.append("\"ticks\":[");
            for (int t = 0; t < l.ticks.length; t++) js.append(t > 0 ? "," : "").append(String.format(Locale.ROOT, "%.4f", l.ticks[t]));
            js.append("],\"tickNames\":[");
            for (int t = 0; t < l.tickNames.length; t++) js.append(t > 0 ? "," : "").append(quote(l.tickNames[t]));
            js.append("],");
            if (l.cats != null) {
                js.append("\"cats\":[");
                for (int t = 0; t < l.cats.size(); t++) js.append(t > 0 ? "," : "").append(quote(l.cats.get(t)));
                js.append("],\"catColors\":[");
                for (int t = 0; t < l.catColors.size(); t++) js.append(t > 0 ? "," : "").append(quote(l.catColors.get(t)));
                js.append("],");
            }
            str(js, "png", "data:image/png;base64," + pngs[q]);
            js.append('}');
        }
        js.append("]}");
        return ParamMapPage.PAGE.replace("__TITLE__", escapeHtml(title)).replace("__DATA__", js.toString());
    }

    /**
     * River basins shown, per island (the user, 2026-11-21: "per island:
     * always show the 5 biggest basins, even if from small rivers; always
     * show the basins with the 10 biggest mouths; if there is interlap,
     * show only once"): the BASINS_BY_AREA largest by land area, and the
     * BASINS_BY_MOUTH with the most water at the mouth. Before: the 24
     * largest on the map by the water at their mouth from 40, then 20,
     * creeks' worth (widthDischarge; first by mistake against minDischarge,
     * half a creek).
     */
    static final int BASINS_BY_AREA = 5, BASINS_BY_MOUTH = 10;
    /** Volcano age layer: a volcano's age is shown at least this (its first colour step), 0 being no volcano. */
    static final double AGE_SHOWN_MIN = 1.0 / 255;
    /** No basin smaller than this (square blocks, m²) is shown, whichever rule picks it (the user, 2026-11-22: "dont show basins with a smaller area than 250000m^2"). */
    static final double BASIN_MIN_AREA = 250_000;
    /** Deltas layers: mouths from this many creeks, each a disc of DELTA_DISC_MIN + DELTA_DISC_PER per doubling of creeks blocks, at most DELTA_DISC_MAX. */
    static final double DELTA_MIN_CREEKS = 5, DELTA_DISC_MIN = 24, DELTA_DISC_PER = 10, DELTA_DISC_MAX = 110;

    /**
     * The mouths (land nodes, see mouths) whose basins are shown, per island:
     * islands are the connected land of the region's node grid (8
     * neighbours, as water flows); a basin's area is its node count.
     */
    private static java.util.BitSet shownBasins(RiverNetwork net, int[] mouth, int n) {
        int nn = mouth.length;
        int[] island = new int[nn], area = new int[nn], queue = new int[nn];
        java.util.Arrays.fill(island, -1);
        for (int c = 0; c < nn; c++) if (mouth[c] >= 0) area[mouth[c]]++;
        java.util.BitSet shown = new java.util.BitSet(nn);
        int islands = 0;
        for (int c0 = 0; c0 < nn; c0++) {
            if (island[c0] >= 0 || net.flow.isOcean(c0)) continue;
            int head = 0, tail = 0, id = islands++;
            island[c0] = id;
            queue[tail++] = c0;
            List<Integer> mouthsHere = new ArrayList<>();
            while (head < tail) {
                int c = queue[head++], i = c % n, j = c / n;
                // Only mouths of a river (a drawn creek or more): coast draining
                // straight into the sea is no river's basin (islets showed dozens
                // of "0 creek" basins).
                // Also where a river leaves the network on land (its receiver past the edge):
                // inland maps, whose rivers all reach the sea off the map, showed no basin at all
                // (the user, 2026-12-05: "there are no river basins in some /resonic maps").
                if (mouth[c] == c && (net.hasEdge(c) || (net.flow.receiver[c] < 0 && !net.flow.isOcean(c) && net.halfWidth[c] > 0))) mouthsHere.add(c);
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                    int ni = i + di, nj = j + dj;
                    if (ni < 0 || nj < 0 || ni >= n || nj >= n) continue;
                    int d = nj * n + ni;
                    if (island[d] >= 0 || net.flow.isOcean(d)) continue;
                    island[d] = id;
                    queue[tail++] = d;
                }
            }
            double cell2 = net.cellSize * net.cellSize;
                        mouthsHere.removeIf(m -> area[m] * cell2 < BASIN_MIN_AREA);
            mouthsHere.sort((a, b) -> Integer.compare(area[b], area[a]));
            for (int k = 0; k < Math.min(BASINS_BY_AREA, mouthsHere.size()); k++) shown.set(mouthsHere.get(k));
            mouthsHere.sort((a, b) -> Double.compare(net.flow.discharge[b], net.flow.discharge[a]));
            for (int k = 0; k < Math.min(BASINS_BY_MOUTH, mouthsHere.size()); k++) shown.set(mouthsHere.get(k));
        }
        return shown;
    }

    /**
     * For every node of a region's network, the land node where its water
     * reaches the sea (the river mouth it drains to), or -1 for sea nodes.
     * Down the receivers, through lakes; every region's border is deep sea,
     * so every path ends in it.
     */
    /** Per mouth node (see mouths): how many creeks start in its basin (drawn channels no drawn channel flows into). */
    private static int[] creekHeads(RiverNetwork net, int[] mouth) {
        int nn = mouth.length;
        boolean[] fed = new boolean[nn];
        for (int c = 0; c < nn; c++) {
            int r = net.flow.receiver[c];
            if (net.hasEdge(c) && r >= 0) fed[r] = true;
        }
        int[] heads = new int[nn];
        for (int c = 0; c < nn; c++) if (net.hasEdge(c) && !fed[c] && mouth[c] >= 0) heads[mouth[c]]++;
        return heads;
    }

    /** Key of the basin of mouth node m in region r's network. */
    private static long basinKey(Region r, int m) {
        return (((long) r.rx & 0xffffL) << 48) ^ (((long) r.rz & 0xffffL) << 32) ^ m;
    }

    /**
     * Where the water of mouth node m of region r's network really reaches the sea:
     * while m lies outside r's own grid (a mouth in the apron, or the network's
     * edge on land), the neighbouring region its position lies in, and the mouth of the node there, up
     * to 8 regions on, only among the map's regions [rx0, rx1] x [rz0, rz1] (no region
     * outside the map is built). {Region, mouth node}.
     */
    private static Object[] terminal(WorldModel world, Region r, int m, Map<Long, int[]> mouthsOf, int rx0, int rx1, int rz0, int rz1) {
        // Also where m is a real mouth past r's own border, in its network's apron
        // (plate worlds: 64 nodes of the neighbours): the basin belongs to the
        // region the mouth lies in, else one basin had two keys and two colours,
        // split at the border (the user, 2026-12-04: "river basins are again being
        // split into 2 by region borders on the resonic map").
        for (int hop = 0; hop < 8; hop++) {
            RiverNetwork net = r.net;
            double px = r.netOriginX() + net.px[m], pz = r.netOriginZ() + net.pz[m];
            int bx = Region.regionOfX(px, world.settings), bz = Region.regionOfZ(pz, world.settings);
            if ((bx == r.rx && bz == r.rz) || bx < rx0 || bx > rx1 || bz < rz0 || bz > rz1) break;
            Region b = world.regionAt(px, pz);
            int ni = Math.max(0, Math.min(b.n - 1, (int) Math.round(b.toU(px)))), nj = Math.max(0, Math.min(b.n - 1, (int) Math.round(b.toV(pz))));
            int[] bm = mouthsOf.computeIfAbsent(((long) b.rx << 32) ^ (b.rz & 0xffffffffL), key -> mouths(b.net));
            int m2 = bm[b.netIndex(ni, nj)];
            if (m2 < 0) break;
            r = b;
            m = m2;
        }
        return new Object[] {r, m};
    }

    private static int[] mouths(RiverNetwork net) {
        int nn = net.flow.receiver.length;
        int[] m = new int[nn];
        java.util.Arrays.fill(m, -1);
        for (int c : net.flow.order) {                                   // receivers before donors
            int r = net.flow.receiver[c];
            m[c] = r < 0 || net.flow.isOcean(r) ? c : m[r];
        }
        return m;
    }

    // ---- drawing ------------------------------------------------------------------------

    private static final int RIVER = 0x2F6FD6, LAKE = 0x3F86E3;

    /**
     * The mesas on the map as the game lays them (WorldModel.mesas; the user, 2026-12-18: "badland heights
     * are not being adequately displayed on resonic map (like the carving of rivers)"): mapGround stepped the
     * badlands whatever lay round them, so a river ran over the tables, while in the game they stand back
     * from water (MESA_WATER_FROM) and from the badlands' edge and come down to them at MESA_SLOPE blocks a
     * block, in canyons along the rivers. Distances in blocks from every water pixel (rivers, side channels,
     * lakes) and every pixel outside the badlands (an 8-way chamfer over the pixels); no pixel goes under its
     * natural ground. The badlands as mesas has them: the share of badlands pixels within 2 DUNE_GRID blocks at
     * least MESA_EDGE (single pixels the climate's noise left out made pits all over the tables). In place, on ground (W x W, blocks over the sea; not where ice lies).
     */
    static void capMesas(float[] ground, float[] natural, float[] ice, boolean[] bad, byte[] water, int W, int bpp) {
        int n = W * W;
        float[] dWater = new float[n], dEdge = new float[n];
        boolean any = false;
        int rp = Math.max(1, (int) Math.round(2.0 * WorldModel.DUNE_GRID / bpp));
        int[] sum = new int[(W + 1) * (W + 1)];                            // summed-area table of bad
        for (int j = 0; j < W; j++) for (int i = 0; i < W; i++)
            sum[(j + 1) * (W + 1) + i + 1] = (bad[j * W + i] ? 1 : 0) + sum[j * (W + 1) + i + 1] + sum[(j + 1) * (W + 1) + i] - sum[j * (W + 1) + i];
        for (int k = 0; k < n; k++) {
            int i = k % W, j = k / W, i0 = Math.max(0, i - rp), i1 = Math.min(W, i + rp + 1), j0 = Math.max(0, j - rp), j1 = Math.min(W, j + rp + 1);
            double share = (sum[j1 * (W + 1) + i1] - sum[j0 * (W + 1) + i1] - sum[j1 * (W + 1) + i0] + sum[j0 * (W + 1) + i0]) / (double) ((i1 - i0) * (j1 - j0));
            boolean inside = share >= WorldModel.MESA_EDGE;
            any |= inside && ground[k] > natural[k];
            dWater[k] = (water[4 * k + 3] & 255) > 0 ? 0 : Float.MAX_VALUE;
            dEdge[k] = inside ? Float.MAX_VALUE : 0;
        }
        if (!any) return;
        chamfer(dWater, W, bpp);
        chamfer(dEdge, W, bpp);
        for (int k = 0; k < n; k++) {
            if (ice[k] > 0 || ground[k] <= natural[k]) continue;
            double room = Math.min(dWater[k] - WorldModel.MESA_WATER_FROM, dEdge[k]);
            ground[k] = (float) Math.max(natural[k], Math.min(ground[k], natural[k] + WorldModel.MESA_SLOPE * room));
        }
    }

    /** Distances (blocks, bpp a pixel) from the 0 pixels of d, in place: two passes of an 8-way chamfer. */
    private static void chamfer(float[] d, int W, int bpp) {
        float a = bpp, b = (float) (bpp * Math.sqrt(2));
        for (int j = 0; j < W; j++) for (int i = 0; i < W; i++) {
            int k = j * W + i;
            float v = d[k];
            if (i > 0) v = Math.min(v, d[k - 1] + a);
            if (j > 0) {
                v = Math.min(v, d[k - W] + a);
                if (i > 0) v = Math.min(v, d[k - W - 1] + b);
                if (i < W - 1) v = Math.min(v, d[k - W + 1] + b);
            }
            d[k] = v;
        }
        for (int j = W - 1; j >= 0; j--) for (int i = W - 1; i >= 0; i--) {
            int k = j * W + i;
            float v = d[k];
            if (i < W - 1) v = Math.min(v, d[k + 1] + a);
            if (j < W - 1) {
                v = Math.min(v, d[k + W] + a);
                if (i < W - 1) v = Math.min(v, d[k + W + 1] + b);
                if (i > 0) v = Math.min(v, d[k + W - 1] + b);
            }
            d[k] = v;
        }
    }

    /** Water of a channel of half width hw (pixels) around (x, y): solid inside, a soft edge, at least a faint line. */
    private static void disc(byte[] img, int w, double x, double y, double hw) {
        double r = Math.max(0.6, hw);
        int i0 = (int) Math.floor(x - r - 1), i1 = (int) Math.ceil(x + r + 1);
        int j0 = (int) Math.floor(y - r - 1), j1 = (int) Math.ceil(y + r + 1);
        for (int j = Math.max(0, j0); j <= Math.min(w - 1, j1); j++) {
            for (int i = Math.max(0, i0); i <= Math.min(w - 1, i1); i++) {
                double d = Math.hypot(i + 0.5 - x, j + 0.5 - y);
                double a = Noise.clamp(r + 0.5 - d, 0, 1) * (hw < 0.6 ? 0.55 + 0.75 * hw : 1);
                if (a > 0) paint(img, w, i, j, RIVER, (int) Math.round(255 * Math.min(1, a)));
            }
        }
    }

    private static void paint(byte[] img, int w, int i, int j, int rgb, int alpha) {
        int o = 4 * (j * w + i);
        if ((img[o + 3] & 255) >= alpha) return;
        img[o] = (byte) (rgb >> 16);
        img[o + 1] = (byte) (rgb >> 8);
        img[o + 2] = (byte) rgb;
        img[o + 3] = (byte) alpha;
    }

    /** Plates layer: boundaries shown within this many nodes. */
    static final int PLATE_BAND = 40;
    /** Smallest volcano marker on the map, parameter pixels (radius). */
    static final int VOLC_MARK = 3;

    /**
     * The Plates group (plate worlds): which plate, the nearest boundary's
     * kind and closing speed, and the volcanoes (Volcanoes; the edifice that
     * builds the most ground at each point).
     */
    private static void plateLayers(WorldModel world, int x0, int z0, int bpp, int PW, Layer plateL, Layer boundL, Layer convL, Layer volcL, Layer volcAgeL, Layer impL, Layer impAgeL) {
        WorldSettings s = world.settings;
        PlateWorld pw = PlateWorld.of(world.seed, s);
        double cell = s.cellSize(), ox = Region.originOfX(0, s), oz = Region.originOfZ(0, s);
        double step = (double) P * bpp / cell;                                    // nodes per parameter pixel
        double gx0 = (x0 + 0.5 * P * bpp - ox) / cell, gz0 = (z0 + 0.5 * P * bpp - oz) / cell;
        Map<Long, Integer> plateId = new LinkedHashMap<>();
        Map<Long, double[]> plateInfo = new HashMap<>();                           // pixels, continental pixels, velocity x, z sums
        // Volcanoes over the map, bucketed by Volcanoes.CELL nodes so each pixel tests only its own few.
        double span = PW * step;
        List<Volcanoes.Volcano> vs = pw.volcanoes.near(gx0, gz0, gx0 + span, gz0 + span);
        int B = Volcanoes.CELL, nb = (int) Math.ceil(span / B) + 1;
        List<List<Volcanoes.Volcano>> buckets = new ArrayList<>();
        for (int q = 0; q < nb * nb; q++) buckets.add(new ArrayList<>());
        for (Volcanoes.Volcano v : vs) {
            double rch = v.reach();
            int b0 = (int) Math.floor((v.x - rch - gx0) / B), b1 = (int) Math.floor((v.x + rch - gx0) / B);
            int c0 = (int) Math.floor((v.z - rch - gz0) / B), c1 = (int) Math.floor((v.z + rch - gz0) / B);
            for (int bz = Math.max(0, c0); bz <= Math.min(nb - 1, c1); bz++)
                for (int bx = Math.max(0, b0); bx <= Math.min(nb - 1, b1); bx++) buckets.get(bz * nb + bx).add(v);
        }
        long[] plateKey = new long[PW * PW];
        boolean[] landPx = new boolean[PW * PW];
        float[] volcR = new float[PW * PW];                                // radius of the volcano shown at each pixel
        java.util.stream.IntStream.range(0, PW).parallel().forEach(pj -> {
            Plates.Sample ps = new Plates.Sample();
            double gz = gz0 + pj * step;
            for (int pi = 0; pi < PW; pi++) {
                double gx = gx0 + pi * step;
                int k = pj * PW + pi;
                pw.plates.sample(gx, gz, ps);
                plateKey[k] = ps.plate;
                landPx[k] = ps.cont > 0;
                double fade = Math.max(0, 1 - ps.boundary / PLATE_BAND);
                convL.v[k] = (float) (ps.conv * fade);
                if (ps.boundary <= PLATE_BAND) {
                    int kind = ps.kind();
                    boolean a = ps.crust > 0, b = ps.crustOther > 0;
                    boundL.v[k] = kind == 0 ? 4 : kind < 0 ? 3 : a && b ? 1 : 2;
                }
                int bx = (int) Math.floor((gx - gx0) / B), bz = (int) Math.floor((gz - gz0) / B);
                if (bx >= 0 && bz >= 0 && bx < nb && bz < nb) {
                    double near = Double.MAX_VALUE, age = 0, shownR = Float.MAX_VALUE;
                    int cat = 0, imp = 0;
                    double impAge = 0;
                    for (Volcanoes.Volcano v : buckets.get(bz * nb + bx)) {
                        double rch = v.reach();
                        if (Math.abs(gx - v.x) > rch || Math.abs(gz - v.z) > rch) continue;
                        if (v.kind == Volcanoes.IMPACT) {
                            if (v.rrShape(gx, gz) < 1.15) { imp = impactCat(v); impAge = v.age; }
                            continue;
                        }
                        // Where several volcanoes shape the ground, the pixel is the one whose centre is nearest, so cinder
                        // cones on a shield's flank show instead of the shield (the user, 2026-12-06: "these volcanoes dont
                        // show in the map", "print an area as belonging to a volcano if it is closer to that volcano than to
                        // another one"); before, the one raising the ground most, which was always the shield.
                        double h = Math.abs(v.heightAt(gx, gz)) + (v.flatWeight(gx, gz) > 0 ? 1 : 0);
                        if (h <= 1e-9) continue;
                        double d = Math.hypot(gx - v.x, gz - v.z);
                        if (d < near) { near = d; cat = v.kind + (v.active ? 4 : 0); age = v.age; shownR = v.radius; }
                    }
                    volcL.v[k] = cat;
                    volcR[k] = (float) shownR;
                    impL.v[k] = imp;
                    impAgeL.v[k] = imp == 0 ? 0f : (float) Math.max(AGE_SHOWN_MIN, impAge);
                    volcAgeL.v[k] = cat == 0 ? 0f : (float) Math.max(AGE_SHOWN_MIN, age);       // 0: no volcano (hidden)
                }
            }
        });
        // Plate numbers in map order (the same map gives the same numbers).
        for (int k = 0; k < PW * PW; k++) {
            Integer id = plateId.get(plateKey[k]);
            if (id == null && plateId.size() < 254) { id = plateId.size() + 1; plateId.put(plateKey[k], id); }
            plateL.v[k] = id == null ? 254 : id;
            double[] info = plateInfo.computeIfAbsent(plateKey[k], key -> new double[2]);
            info[0]++;
            if (landPx[k]) info[1]++;
        }
        // Small cones are a pixel or two on a large map: every edifice gets at least a disc of VOLC_MARK pixels.
        for (Volcanoes.Volcano v : vs) {
            double pi = (v.x - gx0) / step, pj = (v.z - gz0) / step;
            if (v.kind == Volcanoes.IMPACT) {
                int ic = impactCat(v);
                for (int dj = -VOLC_MARK; dj <= VOLC_MARK; dj++) for (int di = -VOLC_MARK; di <= VOLC_MARK; di++) {
                    if (di * di + dj * dj > VOLC_MARK * VOLC_MARK) continue;
                    int qi = (int) Math.round(pi) + di, qj = (int) Math.round(pj) + dj;
                    if (qi < 0 || qj < 0 || qi >= PW || qj >= PW) continue;
                    if (impL.v[qj * PW + qi] == 0) { impL.v[qj * PW + qi] = ic; impAgeL.v[qj * PW + qi] = (float) Math.max(AGE_SHOWN_MIN, v.age); }
                }
                continue;
            }
            int cat = v.kind + (v.active ? 4 : 0);
            for (int dj = -VOLC_MARK; dj <= VOLC_MARK; dj++) for (int di = -VOLC_MARK; di <= VOLC_MARK; di++) {
                if (di * di + dj * dj > VOLC_MARK * VOLC_MARK) continue;
                int qi = (int) Math.round(pi) + di, qj = (int) Math.round(pj) + dj;
                if (qi < 0 || qj < 0 || qi >= PW || qj >= PW) continue;
                int q = qj * PW + qi;
                if (volcL.v[q] == 0 || v.radius < volcR[q] || (v.active && volcL.v[q] <= 4)) { volcL.v[q] = cat; volcR[q] = (float) v.radius; volcAgeL.v[q] = (float) Math.max(AGE_SHOWN_MIN, v.age); }
            }
        }
        // Plate names: number, the way it moves (compass, +z south), share of continental crust seen.
        plateL.cats = new ArrayList<>(List.of("none"));
        plateL.catColors = new ArrayList<>(List.of("#000000"));
        String[] compass = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        for (Map.Entry<Long, Integer> e : plateId.entrySet()) {
            double[] info = plateInfo.get(e.getKey());
            double[] vel = pw.plates.velocity(e.getKey());
            int bearing = (int) Math.round(Math.toDegrees(Math.atan2(vel[0], -vel[1])) + 360) % 360;
            plateL.cats.add(String.format(Locale.ROOT, "Plate %d|moving %s|%.0f %% continental here", e.getValue(),
                compass[(int) Math.round(bearing / 45.0) % 8], 100 * info[1] / Math.max(1, info[0])));
            java.awt.Color c = java.awt.Color.getHSBColor((float) ((e.getValue() * 0.381966) % 1.0), 0.45f, e.getValue() % 2 == 0 ? 0.7f : 0.9f);
            plateL.catColors.add(String.format("#%06x", c.getRGB() & 0xffffff));
        }
        boundL.cats = new ArrayList<>(List.of("none", "collision", "subduction", "spreading", "transform"));
        boundL.catColors = new ArrayList<>(List.of("#000000", "#c92a2a", "#e8590c", "#1c7ed6", "#2f9e44"));
        boundL.hideZero = true;
        volcL.cats = new ArrayList<>(List.of("none", "cinder cone field", "stratovolcano", "shield volcano", "caldera",
            "active cinder cone", "active stratovolcano", "active shield volcano", "active caldera"));
        volcL.catColors = new ArrayList<>(List.of("#000000", "#8a5a44", "#7a4a8a", "#8a7a3a", "#5a6a8a", "#ff6a00", "#ff2a2a", "#ffc400", "#c050ff"));
        volcL.hideZero = true;
        impL.cats = new ArrayList<>(List.of("none"));
        for (String m : Volcanoes.METAL_NAMES) impL.cats.add(m);
        // stony grey, carbonaceous dark brown, achondrite tan, iron rust, stony-iron olive
        impL.catColors = new ArrayList<>(List.of("#000000", "#b0b0b0", "#6a4a34", "#e0c88a", "#e8602a", "#a8c040"));
        impL.hideZero = true;
        impAgeL.hideZero = true;
        impAgeL.tableOnly = true;                        // as Volcano age: shown in the table
        impL.range(0, 255);
        volcAgeL.hideZero = true;
        volcAgeL.tableOnly = true;                       // the user, 2026-12-04: "dont show volcano age as an option, just show it on the right side table"
        plateL.range(0, 255);
        boundL.range(0, 255);
        volcL.range(0, 255);
        convL.range(-2, 2);
    }

    /** Impacts layer category: 1 + metal. */
    private static int impactCat(Volcanoes.Volcano v) {
        return 1 + v.metal;
    }

    private static Layer add(List<Layer> list, Layer layer) {
        list.add(layer);
        return layer;
    }

    /**
     * Colour of ground at b base blocks above sea level (below 0: sea, darker
     * with depth); top = the highest terrain the world allows (base blocks,
     * WorldSettings.heightCapBase times mountainHeight).
     *
     * Above the brown foothills (130) the rock goes dark grey -> light grey ->
     * white over the whole rest of the range, so only the very highest peaks
     * are white. Until 0.1.3 it went 9A9A9A -> white over 150..210, which made
     * every tall mountain one flat white blob (the user: "ground height in the
     * map viewer should [have a] broader range of gray/white as now most
     * mountains can be taller"). Rejected: more stops of hue (e.g. blue-grey
     * peaks), which reads like ice or water on the map.
     */
    static int reliefColor(double b, double top) {
        if (b < 0) return mix(0x5B93CF, 0x1B3A66, Math.min(1, -b / 45.0));
        if (b < 3) return mix(0xD9CFA2, 0x86B062, Noise.clamp((b - 1) / 2, 0, 1));
        if (b < 35) return mix(0x86B062, 0x55913F, (b - 3) / 32);
        if (b < 90) return mix(0x55913F, 0xA0926A, (b - 35) / 55);
        if (b < 130) return mix(0xA0926A, 0x7C7A76, (b - 90) / 40);
        double span = Math.max(60, top - 130);                       // grey..white spread over the rest
        double t = (b - 130) / span;
        if (t < 0.5) return mix(0x7C7A76, 0xB4B4B4, t / 0.5);
        if (t < 0.85) return mix(0xB4B4B4, 0xE4E4E4, (t - 0.5) / 0.35);
        return mix(0xE4E4E4, 0xFFFFFF, (t - 0.85) / 0.15);
    }

    /** Glacier ice on the relief: pale blue, whiter the thicker it is (blocks). */
    static int iceColor(double thick) {
        return mix(0xCFE3F2, 0xF6FAFF, Math.min(1, thick / 40.0));
    }

    /** Light from the north-west and above: 1 on flat ground. dx, dz: slope (blocks per block) towards east and south. */
    static double hillShade(double dx, double dz) {
        double lx = -0.55, ly = 0.75, lz = -0.55, ll = Math.sqrt(lx * lx + ly * ly + lz * lz);
        double nx = -dx, ny = 1, nz = -dz, nl = Math.sqrt(nx * nx + ny * ny + nz * nz);
        double lit = (nx * lx + ny * ly + nz * lz) / (nl * ll), flat = ly / ll;
        return Noise.clamp(lit / flat, 0.45, 1.3);
    }

    static int mix(int a, int b, double t) {
        t = Noise.clamp(t, 0, 1);
        int r = (int) Math.round(((a >> 16) & 255) * (1 - t) + ((b >> 16) & 255) * t);
        int g = (int) Math.round(((a >> 8) & 255) * (1 - t) + ((b >> 8) & 255) * t);
        int bl = (int) Math.round((a & 255) * (1 - t) + (b & 255) * t);
        return (r << 16) | (g << 8) | bl;
    }

    static int shade(int rgb, double f) {
        int r = (int) Math.min(255, Math.round(((rgb >> 16) & 255) * f));
        int g = (int) Math.min(255, Math.round(((rgb >> 8) & 255) * f));
        int b = (int) Math.min(255, Math.round((rgb & 255) * f));
        return (r << 16) | (g << 8) | b;
    }

    // ---- PNG (zlib only: no desktop graphics classes needed in game) --------------------

    /** PNG of w x h pixels with 1 (grey), 3 (RGB) or 4 (RGBA) bytes each, row filters chosen per row. */
    static byte[] png(int w, int h, int channels, byte[] px) {
        int stride = w * channels;
        ByteArrayOutputStream raw = new ByteArrayOutputStream(h * (stride + 1));
        byte[] best = new byte[stride], cand = new byte[stride];
        for (int y = 0; y < h; y++) {
            int o = y * stride, up = o - stride;
            long bestSum = Long.MAX_VALUE;
            int bestType = 0;
            for (int type = 0; type < 5; type++) {
                long sum = 0;
                for (int x = 0; x < stride; x++) {
                    int cur = px[o + x] & 255;
                    int a = x >= channels ? px[o + x - channels] & 255 : 0;
                    int b = y > 0 ? px[up + x] & 255 : 0;
                    int c = x >= channels && y > 0 ? px[up + x - channels] & 255 : 0;
                    int pred = switch (type) {
                        case 0 -> 0;
                        case 1 -> a;
                        case 2 -> b;
                        case 3 -> (a + b) >> 1;
                        default -> paeth(a, b, c);
                    };
                    int f = (cur - pred) & 255;
                    cand[x] = (byte) f;
                    sum += f < 128 ? f : 256 - f;
                }
                if (sum < bestSum) {
                    bestSum = sum;
                    bestType = type;
                    System.arraycopy(cand, 0, best, 0, stride);
                }
            }
            raw.write(bestType);
            raw.write(best, 0, stride);
        }
        Deflater def = new Deflater(6);              // 9 took several times as long for a few % smaller
        def.setInput(raw.toByteArray());
        def.finish();
        ByteArrayOutputStream z = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 16];
        while (!def.finished()) z.write(buf, 0, def.deflate(buf));
        def.end();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10});
        byte[] ihdr = new byte[13];
        putInt(ihdr, 0, w);
        putInt(ihdr, 4, h);
        ihdr[8] = 8;
        ihdr[9] = (byte) (channels == 1 ? 0 : channels == 3 ? 2 : 6);
        chunk(out, "IHDR", ihdr);
        chunk(out, "IDAT", z.toByteArray());
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c, pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
        return pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        byte[] len = new byte[4];
        putInt(len, 0, data.length);
        out.writeBytes(len);
        byte[] t = type.getBytes(StandardCharsets.US_ASCII);
        out.writeBytes(t);
        out.writeBytes(data);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        byte[] c = new byte[4];
        putInt(c, 0, (int) crc.getValue());
        out.writeBytes(c);
    }

    private static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 24);
        b[o + 1] = (byte) (v >>> 16);
        b[o + 2] = (byte) (v >>> 8);
        b[o + 3] = (byte) v;
    }

    // ---- JSON ---------------------------------------------------------------------------

    private static StringBuilder str(StringBuilder sb, String k, String v) {
        return sb.append(quote(k)).append(':').append(quote(v));
    }

    private static StringBuilder num(StringBuilder sb, String k, long v) {
        return sb.append(quote(k)).append(':').append(v);
    }

    private static StringBuilder dbl(StringBuilder sb, String k, double v) {
        return sb.append(quote(k)).append(':').append(String.format(Locale.ROOT, "%.5f", v));
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20 || c == '<' || c == '>' || c == '&') sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String trim(double v) {
        return v == Math.rint(v) ? Long.toString((long) v) : String.format(Locale.ROOT, "%.2f", v);
    }

    /** Offline: java -cp out/classes core.terrain.ParamMap seed x z [radius] [out.html] (default settings, no biome layer). */
    public static void main(String[] a) throws Exception {
        long seed = Long.parseLong(a[0]);
        int x = Integer.parseInt(a[1]), z = Integer.parseInt(a[2]);
        int radius = a.length > 3 ? Integer.parseInt(a[3]) : 4096;
        String out = a.length > 4 ? a[4] : "out/resonic-map.html";
        WorldSettings s = new WorldSettings();
        if (a.length > 5 && a[5].equals("plates")) s.plateContinents = true;
        s.freeze();
        long t0 = System.nanoTime();
        String page = html(new WorldModel(seed, s), x, z, radius, null, "Seed " + seed);
        Path p = Path.of(out);
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        Files.writeString(p, page, StandardCharsets.UTF_8);
        System.out.printf(Locale.ROOT, "wrote %s (%.1f MB) in %.1f s%n", p.toAbsolutePath(), page.length() / 1e6, (System.nanoTime() - t0) / 1e9);
    }
}
