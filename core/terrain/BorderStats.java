package core.terrain;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * How often biomes and features show up inside a small world border (the
 * user, 2026-12-05: to judge what a 2600 or 3000 block border holds). Takes
 * `samples` squares `border` blocks across and reports:
 *   biomes:   per biome, its mean share of the square, and the share of
 *             samples that hold it at all;
 *   features: per feature, the share of samples with at least one and the
 *             mean count per sample. Volcanoes by kind (cinder cone field,
 *             stratovolcano, shield volcano, caldera), and how many of each
 *             are active, as /resonic volcanoes calls
 *             them; river deltas by kind (river, wave, tide, mixed). A volcano
 *             or delta counts when its centre (a field's middle, a delta's
 *             river mouth) lies inside the square. Meteorite impact craters
 *             by meteorite (as /resonic impacts names them), and how many are
 *             over IMPACT_LARGE blocks across (rim diameter) and how many fresh
 *             (age under IMPACT_FRESH: bare rock and ejecta, a sharp rim).
 *
 * USAGE (plain Java; compile core/ into a scratch folder first):
 *   javac -nowarn -d <out> core/util/*.java core/rivers/*.java core/terrain/*.java
 *   java -Xmx6g -cp <out> core.terrain.BorderStats [key=value ...]
 *     border=3000     side of the square, blocks (a world border of that size)
 *     samples=20      how many squares
 *     seed=1          base seed: every sample is a world of its own seed,
 *                     derived from it (the user: "each sample should be from
 *                     a different seed"); each seed is printed as it is done
 *     range=0         0: the square centred on its world's (0, 0), where a
 *                     new world spawns (new worlds pick a random inland
 *                     origin; see WorldModel.chooseOrigin). Over 0: centred
 *                     on a random inland spot within that many blocks of it
 *     step=16         biome spacing, blocks: one surface biome per step x step
 *                     square, read at its middle (32: a quarter as many points)
 *     csv=path.csv    also write every row as CSV
 *     html=path.html  also write the table as a page (bars; light and dark)
 *     threads=4       samples run side by side (default: half the cores, at most 4)
 *   java -cp <out> core.terrain.BorderStats from=run-selfcheck\borderstats\2600-s1-b32.samples
 *                     samples nothing: rebuilds that game run's .txt/.html/.csv
 *                     from its kept samples with this version's table
 *     recount=1       first recount each kept sample's volcanoes and impact
 *                     craters with this version (rows added since, such as
 *                     ", reaching in"); checks they are the game's worlds,
 *                     keeps the old file as .samples.bak
 * Deltas count where their river mouth lies. Volcanoes and craters count when
 * their centre is inside or at least REACH_SHARE (a quarter) of their
 * footprint is; rows "reaching in" say how many of them had the centre outside.
 * Example: java -Xmx6g -cp out core.terrain.BorderStats border=2600 samples=30
 * Each sample builds the 1 to 4 regions under its square: about 20 s a
 * sample on one thread.
 *
 * BIOMES HERE ARE CORE'S OWN CLASSIFIER (WorldModel.surfaceBiome), which the
 * game does not use: in the game vanilla's biome table picks the biome from
 * WorldModel.climate, so these shares are a guide only. For the game's own
 * biomes, and for vanilla structures (villages, temples, ...), run the mod's
 * self-check server: .\gradlew.bat runServer -Pselfcheck=1 "-Pborderstats=3000,20"
 * (dev.resonic.world.BorderStatsRun); it prints the same table with the same
 * feature rows, using this class, and can be stopped and run on later.
 */
public final class BorderStats {
    private BorderStats() {}

    /** A new world's settings, as the mod makes them (WorldModels, ResonicConfig; as BorderCheck). */
    public static WorldSettings newWorldSettings() {
        WorldSettings s = new WorldSettings();
        s.minY = -64; s.maxY = 464; s.seaLevel = 63;
        s.regionCells = 512;
        s.landType = WorldSettings.LAND_CONTINENTS;
        s.landSizeBlocks = 2400;
        s.plateContinents = true;
        s.randomOrigin = true;
        s.deepOceans = true; s.smallPlateaus = true; s.fewerPlateaus = true; s.biomesV2 = true;
        s.smallCaveMouths = true; s.deltasV2 = true; s.gentleFalls = true; s.realShoreBeaches = true; s.rockySteepSlopes = true;
        s.plateMushroomIslands = true; s.inlandSeaLakes = true;
        return s;
    }

    public static void main(String[] args) throws IOException {
        Map<String, String> a = new HashMap<>();
        for (String s : args) {
            int e = s.indexOf('=');
            if (e < 0) throw new IllegalArgumentException("arguments are key=value, got " + s);
            a.put(s.substring(0, e).toLowerCase(Locale.ROOT), s.substring(e + 1));
        }
        if (a.containsKey("from")) {
            if (a.getOrDefault("recount", "0").equals("1")) recount(Path.of(a.get("from")));
            rebuild(Path.of(a.get("from")));
            return;
        }
        int border = Integer.parseInt(a.getOrDefault("border", "3000"));
        int samples = Integer.parseInt(a.getOrDefault("samples", "20"));
        if (a.containsKey("mode")) throw new IllegalArgumentException("mode= is gone: every sample has its own seed; range=N centres them on random land within N of 0 0");
        long seed = Long.parseLong(a.getOrDefault("seed", "1"));
        int range = Integer.parseInt(a.getOrDefault("range", "0"));
        int step = Integer.parseInt(a.getOrDefault("step", "16"));

        int threads = Integer.parseInt(a.getOrDefault("threads", String.valueOf(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)))));

        Table t = new Table();
        long t0 = System.nanoTime();
        java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        List<java.util.concurrent.Future<Object[]>> results = new ArrayList<>();
        for (int k = 0; k < samples; k++) {
            final int kk = k;
            results.add(pool.submit(() -> {
                long sd = core.util.Hash.of(seed, kk, 0x42535441L);           // a seed of its own per sample
                WorldModel w = new WorldModel(sd, newWorldSettings().freeze());
                int[] c = range > 0 ? landCentre(w, new java.util.Random(sd), range) : new int[] {0, 0};
                int cx = c[0], cz = c[1];
                double x0 = cx - border / 2.0, z0 = cz - border / 2.0, x1 = x0 + border, z1 = z0 + border;
                Map<String, Long> biomes = new HashMap<>();
                long cells = 0;
                for (double z = z0 + step / 2.0; z < z1; z += step) for (double x = x0 + step / 2.0; x < x1; x += step) {
                    biomes.merge(w.surfaceBiome((int) Math.floor(x), (int) Math.floor(z)).id, 1L, Long::sum);
                    cells++;
                }
                Map<String, Integer> f = features(w, x0, z0, x1, z1);
                forgetPlateWorld(w.settings);                                   // or every sample's plates stay in memory
                System.err.printf(Locale.ROOT, "sample %d/%d done: seed %d, centre %d %d (%.0f s)%n", done.incrementAndGet(), samples, w.seed, cx, cz,
                    (System.nanoTime() - t0) / 1e9);
                return new Object[] {biomes, cells, f};
            }));
        }
        try {
            for (java.util.concurrent.Future<Object[]> r : results) {
                Object[] o = r.get();
                @SuppressWarnings("unchecked") Map<String, Long> b = (Map<String, Long>) o[0];
                @SuppressWarnings("unchecked") Map<String, Integer> f = (Map<String, Integer>) o[2];
                t.addBiomes(b, (Long) o[1]);
                t.addFeatures(f);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            pool.shutdown();
        }
        String title = String.format(Locale.ROOT, "Border stats: %d samples of a %d x %d border\n%s, plate continents, new-world settings; biomes from core's own classifier (a guide only)",
            samples, border, border, "A random seed each, " + (range > 0 ? "centred on land within " + range + " of 0 0" : "centred on 0 0 where a new world spawns"));
        for (String line : t.report(title)) System.out.println(line);
        String csv = a.get("csv");
        if (csv != null) {
            Path p = Path.of(csv);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, t.csv(), StandardCharsets.UTF_8);
            System.out.println("CSV written: " + p.toAbsolutePath());
        }
        String html = a.get("html");
        if (html != null) {
            Path p = Path.of(html);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, t.html(title), StandardCharsets.UTF_8);
            System.out.println("Page written: " + p.toAbsolutePath());
        }
    }

    /**
     * The game run's title (BorderStatsRun uses it too): border, how many
     * samples of how many, base seed, range and biome step.
     */
    public static String runTitle(int border, int range, long base, int step, int done, int samples, boolean anyBiomes) {
        return runTitle(border, range, base, step, done, samples, anyBiomes, false);
    }

    /** runTitle, or (vanilla) for a run on vanilla's default overworld, centred on its world spawn. */
    public static String runTitle(int border, int range, long base, int step, int done, int samples, boolean anyBiomes, boolean vanilla) {
        if (vanilla) return String.format(Locale.ROOT, "Vanilla border stats: %d x %d border, %d of %d samples\nEach sample a random seed (base %d; the same seeds as the Resonic run) with vanilla's default overworld, %s; a surface biome every %d blocks",
            border, border, done, samples, base, range > 0 ? "centred on a random spot within " + range + " of the world spawn" : "centred on the world spawn", step);
        return String.format(Locale.ROOT, "Resonic border stats: %d x %d border, %d of %d samples\nEach sample a random seed (base %d) with new-world settings, %s; a surface biome every %d blocks%s",
            border, border, done, samples, base,
            range > 0 ? "centred on land within " + range + " of 0 0" : "centred on 0 0 (where a new world spawns)", step,
            anyBiomes || done == 0 ? "" : " (no biome table: biomes left out)");
    }

    /**
     * Rebuilds the .txt, .html and .csv beside a .samples file a game run kept
     * (run-selfcheck\borderstats\NAME.samples), with this version's table, and
     * prints it: no sampling. The name (border[-r range]-s seed[-b step]) gives the title.
     */
    static void rebuild(Path samplesFile) throws IOException {
        Table t = new Table();
        int done = 0;
        for (String s : Files.readAllLines(samplesFile, StandardCharsets.UTF_8)) if (t.addLine(s)) done++;
        String file = samplesFile.getFileName().toString();
        String name = file.endsWith(".samples") ? file.substring(0, file.length() - 8) : file;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)(?:-r(\\d+))?-s(-?\\d+)(?:-b(\\d+))?(-vanilla)?").matcher(name);
        String title = m.matches()
            ? runTitle(Integer.parseInt(m.group(1)), m.group(2) == null ? 0 : Integer.parseInt(m.group(2)), Long.parseLong(m.group(3)),
                m.group(4) == null ? 16 : Integer.parseInt(m.group(4)), done, done, t.hasBiomes(), m.group(5) != null)
            : "Resonic border stats: " + name + ", " + done + " samples";
        Path dir = samplesFile.toAbsolutePath().getParent();
        Files.writeString(dir.resolve(name + ".txt"), String.join(System.lineSeparator(), t.text(title)) + System.lineSeparator(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(name + ".csv"), t.csv(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(name + ".html"), t.html(title), StandardCharsets.UTF_8);
        for (String line : t.report(title)) System.out.println(line);
        System.out.println("Rewritten from " + done + " samples: " + dir.resolve(name + ".html") + " (and .txt, .csv)");
    }

    /**
     * Recounts the volcano and impact crater rows of every sample in a game
     * run's .samples file with this version (plateFeatures, from each line's
     * seed and centre), so rows added later (", reaching in") cover samples
     * taken before; the old file is kept as .samples.bak. Each sample's old
     * counts of volcanoes and craters with their centre inside are checked
     * against the new: a mismatch means the world is not the one the game
     * made (or volcanoes changed since), and nothing is written.
     */
    static void recount(Path samplesFile) throws IOException {
        String file = samplesFile.getFileName().toString();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)(?:-r\\d+)?-s-?\\d+(?:-b\\d+)?\\.samples").matcher(file);
        if (!m.matches()) throw new IllegalArgumentException("recount needs a game run's file, named border[-r range]-s seed[-b step].samples: " + file);
        int border = Integer.parseInt(m.group(1));
        List<String> lines = Files.readAllLines(samplesFile, StandardCharsets.UTF_8);
        String[] out = new String[lines.size()];
        java.util.concurrent.atomic.AtomicInteger bad = new java.util.concurrent.atomic.AtomicInteger(), done = new java.util.concurrent.atomic.AtomicInteger();
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        List<java.util.concurrent.Future<?>> jobs = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            final int li = i;
            jobs.add(pool.submit(() -> {
                String s = lines.get(li);
                String[] p = s.split("\\|", -1);
                if (p.length != 6) { out[li] = s; return; }
                long seed = Long.parseLong(p[0]);
                int x = Integer.parseInt(p[1]), z = Integer.parseInt(p[2]);
                int x0 = x - border / 2, z0 = z - border / 2;                   // as BorderStatsRun places the square
                WorldModel w = new WorldModel(seed, newWorldSettings().freeze());
                Map<String, Integer> f = plateFeatures(w, x0, z0, x0 + border, z0 + border);
                forgetPlateWorld(w.settings);
                Map<String, String> old = new LinkedHashMap<>();
                for (String e : p[5].split(";")) if (!e.isEmpty()) old.put(e.substring(0, e.lastIndexOf('=')), e.substring(e.lastIndexOf('=') + 1));
                // those with their centre inside, the same in any version: "any" less "any reaching in"
                for (String k : new String[] {"volcano: any", "impact crater: any"}) {
                    if (!old.containsKey(k)) continue;
                    String r = k + " reaching in";
                    // samples from the version where "any" did not hold the ones reaching in had "any, in or reaching in" beside it
                    boolean oldApart = old.containsKey(k.replace("any", "any, in or reaching in"));
                    int was = Integer.parseInt(old.get(k)) - (old.containsKey(r) && !oldApart ? Integer.parseInt(old.get(r)) : 0);
                    int now = f.get(k) - f.getOrDefault(r, 0);
                    if (was != now) {
                        bad.incrementAndGet();
                        System.err.printf(Locale.ROOT, "seed %d: %s with the centre inside was %d, now %d%n", seed, k, was, now);
                    }
                }
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> e : old.entrySet())
                    if (!e.getKey().startsWith("volcano: ") && !e.getKey().startsWith("impact crater: ")) sb.append(e.getKey()).append('=').append(e.getValue()).append(';');
                f.forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
                out[li] = p[0] + '|' + p[1] + '|' + p[2] + '|' + p[3] + '|' + p[4] + '|' + sb;
                System.err.printf(Locale.ROOT, "recounted %d/%d%n", done.incrementAndGet(), lines.size());
                return;
            }));
        }
        try {
            for (java.util.concurrent.Future<?> j : jobs) j.get();
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            pool.shutdown();
        }
        if (bad.get() > 0) throw new IllegalStateException(bad.get() + " counts differ from the game's: not the same worlds; nothing written");
        Files.copy(samplesFile, samplesFile.resolveSibling(file + ".bak"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(samplesFile, String.join("\n", out) + "\n", StandardCharsets.UTF_8);
        System.err.println("recounted volcanoes and impact craters in " + lines.size() + " samples; old file kept as " + file + ".bak");
    }

    /** "medium_house_2" before "medium_house_10": by the trailing number, then by name. */
    static int naturalOrder(String a, String b) {
        java.util.regex.Matcher ma = java.util.regex.Pattern.compile("^(.*?)(\\d+)$").matcher(a), mb = java.util.regex.Pattern.compile("^(.*?)(\\d+)$").matcher(b);
        if (ma.matches() && mb.matches() && ma.group(1).equals(mb.group(1)))
            return Long.compare(Long.parseLong(ma.group(2)), Long.parseLong(mb.group(2)));
        return a.compareTo(b);
    }

    /**
     * Drops the plate world PlateWorld.of keeps for these settings. Its
     * WeakHashMap never lets it go: the key (the settings) is held by its own
     * value (PlateWorld.s), and a plate world carries hundreds of MB of
     * caches, so a tool making a world per sample ran out of memory after
     * about 13 (the user's run, 2026-12-05). For tools that make many worlds;
     * the settings must be that world's own object (WorldSettings compares by
     * identity), so no other world is touched. By reflection, as PlateWorld
     * was being changed by others then; a PlateWorld.forget would be cleaner.
     */
    public static void forgetPlateWorld(WorldSettings s) {
        try {
            java.lang.reflect.Field f = PlateWorld.class.getDeclaredField("WORLDS");
            f.setAccessible(true);
            Map<?, ?> worlds = (Map<?, ?>) f.get(null);
            synchronized (worlds) {
                worlds.remove(s);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("PlateWorld.WORLDS is gone: update BorderStats.forgetPlateWorld", e);
        }
    }

    /** A random spot within range of (0, 0) on planned land (WorldModel.coarseLand), as a spawn would be; any spot after 2000 tries. */
    public static int[] landCentre(WorldModel w, java.util.Random rnd, int range) {
        for (int t = 0; t < 2000; t++) {
            int x = rnd.nextInt(2 * range + 1) - range, z = rnd.nextInt(2 * range + 1) - range;
            if (w.coarseLand(x, z)) return new int[] {x, z};
        }
        return new int[] {rnd.nextInt(2 * range + 1) - range, rnd.nextInt(2 * range + 1) - range};
    }

    /** Feature row names, in report order. */
    static final String[] VOLCANO_KINDS = {"cinder cone field", "stratovolcano", "shield volcano", "caldera"};
    /** An impact younger than this counts as fresh (TECTONICS-PLAN.md, meteorite impacts: "fresh < 0.15"). */
    static final double IMPACT_FRESH = 0.15;
    /** An impact whose rim is wider than this (blocks across) counts as large (the user, 2026-12-05: "if bigger than 150 meters across"). */
    static final int IMPACT_LARGE = 150;
    static final String[] DELTA_KINDS = {"?", "river", "wave", "tide", "mixed", "cliff"};

    /**
     * A volcano or crater whose centre lies outside the square still counts as
     * "reaching in" when at least this share of its footprint lies inside (the
     * user, 2026-12-05: "can it be outside with a large part of it falling inside the map?").
     */
    static final double REACH_SHARE = 0.25;

    /** The share of the disc (cx, cz, r) inside the box [x0, x1) x [z0, z1), from a 32 x 32 grid over the disc. */
    static double shareInside(double cx, double cz, double r, double x0, double z0, double x1, double z1) {
        if (r <= 0) return cx >= x0 && cx < x1 && cz >= z0 && cz < z1 ? 1 : 0;
        if (cx + r <= x0 || cx - r >= x1 || cz + r <= z0 || cz - r >= z1) return 0;
        int in = 0, all = 0, n = 32;
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
            double dx = (i + 0.5) / n * 2 - 1, dz = (j + 0.5) / n * 2 - 1;
            if (dx * dx + dz * dz > 1) continue;
            all++;
            double x = cx + dx * r, z = cz + dz * r;
            if (x >= x0 && x < x1 && z >= z0 && z < z1) in++;
        }
        return all == 0 ? 0 : (double) in / all;
    }

    /** Volcanoes and impact craters at most this far across past a square's edge are looked for (the largest crater is about 1,750 across). */
    static final double FOOTPRINT_REACH = 2000;

    /**
     * The volcano and impact crater rows (features without deltas): these come
     * from the plate world alone, with no region made, so they are quick.
     * A volcano or crater counts (in every row) when its centre lies in the
     * square or at least REACH_SHARE of its footprint does (a volcano's base
     * radius, a crater's rim; a cone field's is its largest cone, so a
     * spread-out field reaches in less often than it should). Rows
     * ", reaching in" count those of them whose centre lies outside.
     */
    public static Map<String, Integer> plateFeatures(WorldModel w, double x0, double z0, double x1, double z1) {
        Map<String, Integer> out = new LinkedHashMap<>();
        // every row, so a kind no sample has still shows (0 %)
        for (String k : VOLCANO_KINDS) {
            out.put("volcano: " + k, 0);
            out.put("volcano: " + k + ", active", 0);
            out.put("volcano: " + k + ", reaching in", 0);
        }
        for (String m : Volcanoes.METAL_NAMES) out.put("impact crater: " + m, 0);
        double cx = (x0 + x1) / 2, cz = (z0 + z1) / 2, reach = Math.hypot(x1 - x0, z1 - z0) / 2 + 1 + FOOTPRINT_REACH;
        int all = 0, active = 0, vReach = 0, impacts = 0, fresh = 0, large = 0, iReach = 0;
        for (WorldModel.VolcanoInfo v : w.volcanoesNear(cx, cz, reach, Integer.MAX_VALUE)) {
            // counted in every row when the centre is in, or enough of it reaches in
            // (the user, 2026-12-05: "should be counted in the main %, like any volcano")
            if (v.x() < x0 || v.x() >= x1 || v.z() < z0 || v.z() >= z1) {
                if (shareInside(v.x(), v.z(), v.radius(), x0, z0, x1, z1) < REACH_SHARE) continue;
                vReach++;
                out.merge("volcano: " + v.kind() + ", reaching in", 1, Integer::sum);
            }
            all++;
            out.merge("volcano: " + v.kind(), 1, Integer::sum);
            // active: what /resonic volcanoes shows (calderas too: they erupt inside)
            if (v.active()) {
                active++;
                out.merge("volcano: " + v.kind() + ", active", 1, Integer::sum);
            }
        }
        out.put("volcano: any", all);
        out.put("volcano: any active", active);
        out.put("volcano: any reaching in", vReach);
        for (WorldModel.ImpactInfo im : w.impactCraters(cx, cz, reach, Integer.MAX_VALUE)) {   // rows of their own, by meteorite
            if (im.x() < x0 || im.x() >= x1 || im.z() < z0 || im.z() >= z1) {
                if (shareInside(im.x(), im.z(), im.across() / 2.0, x0, z0, x1, z1) < REACH_SHARE) continue;
                iReach++;
            }
            impacts++;
            out.merge("impact crater: " + im.meteorite(), 1, Integer::sum);
            if (im.age() < IMPACT_FRESH) fresh++;
            if (im.across() > IMPACT_LARGE) large++;
        }
        out.put("impact crater: any", impacts);
        out.put("impact crater: any fresh", fresh);
        out.put("impact crater: any over " + IMPACT_LARGE + " blocks across", large);
        out.put("impact crater: any reaching in", iReach);
        return out;
    }

    /**
     * The mod's own features whose centre lies in the box [x0, x1) x [z0, z1)
     * (world blocks): row name to count. Plate worlds only for volcanoes.
     * Builds the regions under the box (for the deltas).
     */
    public static Map<String, Integer> features(WorldModel w, double x0, double z0, double x1, double z1) {
        Map<String, Integer> out = new LinkedHashMap<>(plateFeatures(w, x0, z0, x1, z1));
        for (int k = DeltaScore.RIVER; k <= DeltaScore.MIXED; k++) out.put("river delta: " + DELTA_KINDS[k], 0);
        int deltas = 0;
        int rx0 = Region.regionOfX(x0, w.settings), rx1 = Region.regionOfX(x1 - 1e-6, w.settings);
        int rz0 = Region.regionOfZ(z0, w.settings), rz1 = Region.regionOfZ(z1 - 1e-6, w.settings);
        for (int rz = rz0; rz <= rz1; rz++) for (int rx = rx0; rx <= rx1; rx++) {
            Region r = w.region(rx, rz);
            if (r.deltas == null) continue;
            for (Deltas.Built d : r.deltas) {
                if (d.x() < x0 || d.x() >= x1 || d.z() < z0 || d.z() >= z1) continue;
                deltas++;
                int kind = d.score() == null ? 0 : d.score().kind();
                out.merge("river delta: " + DELTA_KINDS[Math.max(0, Math.min(DELTA_KINDS.length - 1, kind))], 1, Integer::sum);
            }
        }
        out.put("river delta: any", deltas);
        return out;
    }

    /**
     * Sums over samples, and the table. Rows that never occurred in a sample
     * still count it (zero); every row seen in any sample is reported.
     */
    public static final class Table {
        private int biomeSamples, featureSamples;
        private final Map<String, double[]> biome = new TreeMap<>();      // {sum of shares, samples present}
        private final Map<String, long[]> feature = new TreeMap<>();      // {total count, samples present, samples that measured it}
        private final Map<String, Long> villageCount = new TreeMap<>();    // village kind -> villages, in samples that recorded houses
        private final Map<String, Long> variantVillageCount = new TreeMap<>();   // the same, in samples that recorded house variants

        /** One sample's biome cells: biome id to cells, of total cells. */
        public void addBiomes(Map<String, Long> cells, long total) {
            biomeSamples++;
            for (Map.Entry<String, Long> e : cells.entrySet()) {
                if (e.getValue() <= 0) continue;
                double[] v = biome.computeIfAbsent(e.getKey(), k -> new double[2]);
                v[0] += (double) e.getValue() / Math.max(1, total);
                v[1]++;
            }
        }

        /**
         * Rows never reported, though old samples may hold them: nether ruined
         * portals are only ever placed in the nether (the user, 2026-12-05:
         * "we wont find any of those in the overworld").
         */
        static final java.util.Set<String> HIDDEN = java.util.Set.of("structure: minecraft:ruined_portal_nether");

        /** One sample's features: row name to count (0 allowed). */
        public void addFeatures(Map<String, Integer> counts) {
            featureSamples++;
            // villages by kind, from samples that recorded their houses (any village has some)
            if (counts.keySet().stream().anyMatch(k -> k.startsWith("village house: "))) {
                for (Map.Entry<String, Integer> e : counts.entrySet())
                    if (e.getKey().startsWith("structure: minecraft:village_"))
                        villageCount.merge(e.getKey().substring("structure: minecraft:village_".length()), (long) e.getValue(), Long::sum);
            }
            // the same for samples that recorded each house variant (kept since 2026-12-08)
            if (counts.keySet().stream().anyMatch(k -> k.startsWith("village house variant: "))) {
                for (Map.Entry<String, Integer> e : counts.entrySet())
                    if (e.getKey().startsWith("structure: minecraft:village_"))
                        variantVillageCount.merge(e.getKey().substring("structure: minecraft:village_".length()), (long) e.getValue(), Long::sum);
            }
            for (Map.Entry<String, Integer> e : counts.entrySet()) {
                if (HIDDEN.contains(e.getKey())) continue;
                long[] v = feature.computeIfAbsent(e.getKey(), k -> new long[3]);
                v[0] += e.getValue();
                if (e.getValue() > 0) v[1]++;
                v[2]++;
            }
        }

        /**
         * A sample line as BorderStatsRun keeps it (seed|x|z|cells|biome=n;..|feature=n;..)
         * into the table; false if the line is not one (a line cut short when a run was stopped).
         */
        public boolean addLine(String s) {
            String[] p = s.split("\\|", -1);
            if (p.length != 6) return false;
            try {
                long cells = Long.parseLong(p[3]);
                Map<String, Long> biomes = new HashMap<>();
                for (String e : p[4].split(";")) if (!e.isEmpty()) biomes.put(e.substring(0, e.lastIndexOf('=')), Long.parseLong(e.substring(e.lastIndexOf('=') + 1)));
                Map<String, Integer> features = new LinkedHashMap<>();
                for (String e : p[5].split(";")) if (!e.isEmpty()) features.put(e.substring(0, e.lastIndexOf('=')), Integer.parseInt(e.substring(e.lastIndexOf('=') + 1)));
                if (cells > 0) addBiomes(biomes, cells);
                addFeatures(features);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }

        /** Whether any sample had biomes. */
        public boolean hasBiomes() {
            return biomeSamples > 0;
        }

        /**
         * One row of a section: label, the barred value (0 .. 100 %), the other
         * value, the mean over the samples that have it (NaN: none has it);
         * sub rows are indented under the one above.
         */
        private record Row(String label, double main, double second, double third, boolean sub, String tip) {}

        /** A section: rows, the columns' headings; bars scale to 100 % or (area) to the largest row. */
        private record Section(String title, String mainHead, String secondHead, String secondFmt, String thirdHead, String thirdFmt,
                               boolean scaleToMax, List<Row> rows, String count) {
            /** count: what the heading counts ("100 samples"); null: the samples. */
            Section(String title, String mainHead, String secondHead, String secondFmt, String thirdHead, String thirdFmt, boolean scaleToMax, List<Row> rows) {
                this(title, mainHead, secondHead, secondFmt, thirdHead, thirdFmt, scaleToMax, rows, null);
            }
        }

        /**
         * Per village kind, its house types: the share of those villages with
         * one, the mean per village and the mean in villages with one (rows
         * "village house: kind: type" and "village house in: kind: type", from
         * BorderStatsRun). Samples taken before these rows count no village.
         */
        private List<Section> villageHouses() {
            Map<String, List<String>> types = new TreeMap<>();
            for (String k : feature.keySet()) {
                if (!k.startsWith("village house: ")) continue;
                String[] p = k.substring(15).split(": ", 2);
                types.computeIfAbsent(p[0], x -> new ArrayList<>()).add(p[1]);
            }
            List<Section> out = new ArrayList<>();
            for (Map.Entry<String, List<String>> e : types.entrySet()) {
                String kind = e.getKey();
                // villages of this kind in the samples that recorded houses
                long villages = villageCount.getOrDefault(kind, 0L);
                if (villages == 0) continue;
                List<Row> rows = new ArrayList<>();
                e.getValue().stream().sorted((p, q) -> {
                    long a = f("village house: " + kind + ": " + p)[0], b = f("village house: " + kind + ": " + q)[0];
                    return a != b ? Long.compare(b, a) : p.compareTo(q);
                }).forEach(type -> {
                    long total = f("village house: " + kind + ": " + type)[0], with = f("village house in: " + kind + ": " + type)[0];
                    double in = 100.0 * with / villages, mean = (double) total / villages, where = with > 0 ? (double) total / with : Double.NaN;
                    String label = type.replace('_', ' ');
                    rows.add(new Row(label, in, mean, where, false, String.format(Locale.ROOT,
                        "%s: in %d of %d %s villages, %d in all (%.2f per village%s)", label, with, villages, kind, total, mean,
                        with > 0 ? String.format(Locale.ROOT, ", %.2f per village that has one", where) : "")));
                    // each variant under it (rows "village house variant: kind: type: variant"), over the villages that recorded variants
                    long vv = variantVillageCount.getOrDefault(kind, 0L);
                    if (vv == 0) return;
                    String pre = "village house variant: " + kind + ": " + type + ": ";
                    List<String> vars = feature.keySet().stream().filter(k -> k.startsWith(pre)).map(k -> k.substring(pre.length()))
                        .sorted(BorderStats::naturalOrder).toList();
                    if (vars.size() < 2) return;                       // one variant: the type's own row says it all
                    vars.forEach(var -> {
                            long vt = f(pre + var)[0], vw = f("village house variant in: " + kind + ": " + type + ": " + var)[0];
                            String vl = var.replace('_', ' ');
                            double vm = (double) vt / vv, vwh = vw > 0 ? (double) vt / vw : Double.NaN;
                            rows.add(new Row("  " + vl, 100.0 * vw / vv, vm, vwh, true, String.format(Locale.ROOT,
                                "%s: in %d of %d %s villages (those that recorded variants), %d in all (%.2f per village%s)", vl, vw, vv, kind, vt, vm,
                                vw > 0 ? String.format(Locale.ROOT, ", %.2f per village that has one", vwh) : "")));
                        });
                });
                String title = Character.toUpperCase(kind.charAt(0)) + kind.substring(1) + " village houses";
                out.add(new Section(title, "villages with one", "mean per village", "%.2f", "mean where present", "%.2f", false, rows,
                    villages + (villages == 1 ? " village" : " villages")));
            }
            return out;
        }

        /** Centre outside the square, at least REACH_SHARE of it inside. */
        private static final String REACH_LABEL = "  reaching in (centre outside)";

        private static final String FEATURE_MAIN = "samples with one", FEATURE_SECOND = "mean per sample", FEATURE_THIRD = "mean where present";

        private static Section featureSection(String title, List<Row> rows) {
            return new Section(title, FEATURE_MAIN, FEATURE_SECOND, "%.2f", FEATURE_THIRD, "%.2f", false, rows);
        }

        private long[] f(String key) {
            return feature.getOrDefault(key, new long[3]);
        }

        private Row featureRow(String label, String key, boolean sub) {
            long[] v = f(key);
            // over the samples that measured it: a row added to the tool later counts only samples taken since
            long n = v[2] > 0 ? v[2] : featureSamples;
            double in = 100.0 * v[1] / Math.max(1, n), mean = (double) v[0] / Math.max(1, n);
            double where = v[1] > 0 ? (double) v[0] / v[1] : Double.NaN;   // the user: the mean count "in the worlds where it exists"
            return new Row(label, in, mean, where, sub, String.format(Locale.ROOT, "%s: in %d of %d samples, %d in all (%.2f per sample%s)%s",
                label.trim(), v[1], n, v[0], mean, v[1] > 0 ? String.format(Locale.ROOT, ", %.2f per sample that has one", where) : "",
                n < featureSamples ? " (measured in " + n + " of the " + featureSamples + " samples only)" : ""));
        }

        /** What a section's heading counts: its own count, else the samples. */
        private String countText(Section s) {
            return s.count() != null ? s.count() : (s.title().equals("Surface biomes") ? biomeSamples : featureSamples) + " samples";
        }

        private static String fmt(String f, double v) {
            return Double.isNaN(v) ? "-" : String.format(Locale.ROOT, f, v);
        }

        /** The results in sections, in reading order. */
        private List<Section> sections() {
            List<Section> out = new ArrayList<>();
            int ns = Math.max(1, biomeSamples);
            if (biomeSamples > 0) {
                List<Row> rows = new ArrayList<>();
                biome.entrySet().stream().sorted((p, q) -> Double.compare(q.getValue()[0], p.getValue()[0])).forEach(e -> {
                    double area = 100 * e.getValue()[0] / ns, in = 100 * e.getValue()[1] / ns;
                    // the share of the area in the samples that have it at all (the user: "ignore all 0% fillings")
                    double where = e.getValue()[1] > 0 ? 100 * e.getValue()[0] / e.getValue()[1] : Double.NaN;
                    rows.add(new Row(pretty(e.getKey()), area, in, where, false, String.format(Locale.ROOT,
                        "%s: %.2f %% of the area on average, in %d of %d samples, %.2f %% of the area in those",
                        pretty(e.getKey()), area, (long) e.getValue()[1], biomeSamples, where)));
                });
                out.add(new Section("Surface biomes", "mean share of the area", "in samples", "%.0f %%", "share where present", "%.2f %%", true, rows));
            }
            if (featureSamples == 0) return out;
            java.util.Set<String> used = new java.util.HashSet<>();
            // vanilla's (and datapacks') structures, the most often found first
            List<Row> st = new ArrayList<>();
            feature.entrySet().stream().filter(e -> e.getKey().startsWith("structure: "))
                .sorted((p, q) -> p.getValue()[1] != q.getValue()[1] ? Long.compare(q.getValue()[1], p.getValue()[1])
                    : p.getValue()[0] != q.getValue()[0] ? Long.compare(q.getValue()[0], p.getValue()[0]) : p.getKey().compareTo(q.getKey()))
                .forEach(e -> { used.add(e.getKey()); st.add(featureRow(pretty(e.getKey().substring(11)), e.getKey(), false)); });
            if (!st.isEmpty()) out.add(featureSection("Structures", st));
            // volcanoes: all, then each kind, each with its active ones under it
            List<Row> vo = new ArrayList<>();
            vo.add(featureRow("any volcano", "volcano: any", false));
            vo.add(featureRow("  active", "volcano: any active", true));
            boolean reach = feature.containsKey("volcano: any reaching in");   // samples taken before these rows lack them
            if (reach) vo.add(featureRow(REACH_LABEL, "volcano: any reaching in", true));
            for (String k : VOLCANO_KINDS) {
                vo.add(featureRow(k, "volcano: " + k, false));
                vo.add(featureRow("  active", "volcano: " + k + ", active", true));
                if (reach) vo.add(featureRow(REACH_LABEL, "volcano: " + k + ", reaching in", true));
            }
            if (feature.keySet().stream().anyMatch(k -> k.startsWith("volcano: "))) {
                feature.keySet().stream().filter(k -> k.startsWith("volcano: ")).forEach(used::add);
                out.add(featureSection("Volcanoes", vo));
            }
            // impact craters: all, the fresh ones, then by meteorite
            if (feature.keySet().stream().anyMatch(k -> k.startsWith("impact crater: "))) {
                List<Row> im = new ArrayList<>();
                im.add(featureRow("any impact crater", "impact crater: any", false));
                im.add(featureRow("  over " + IMPACT_LARGE + " blocks across", "impact crater: any over " + IMPACT_LARGE + " blocks across", true));
                im.add(featureRow("  fresh", "impact crater: any fresh", true));
                if (feature.containsKey("impact crater: any reaching in")) im.add(featureRow(REACH_LABEL, "impact crater: any reaching in", true));
                for (String m : Volcanoes.METAL_NAMES) im.add(featureRow(m + " meteorite", "impact crater: " + m, false));
                feature.keySet().stream().filter(k -> k.startsWith("impact crater: ")).forEach(used::add);
                out.add(featureSection("Impact craters", im));
            }
            // river deltas: all, then by what shapes them
            if (feature.keySet().stream().anyMatch(k -> k.startsWith("river delta: "))) {
                List<Row> de = new ArrayList<>();
                de.add(featureRow("any river delta", "river delta: any", false));
                for (int k = DeltaScore.RIVER; k <= DeltaScore.MIXED; k++)
                    de.add(featureRow(DELTA_KINDS[k].equals("mixed") ? "mixed" : DELTA_KINDS[k] + "-dominated", "river delta: " + DELTA_KINDS[k], false));
                feature.keySet().stream().filter(k -> k.startsWith("river delta: ")).forEach(used::add);
                out.add(featureSection("River deltas", de));
            }
            List<Row> other = new ArrayList<>();
            for (String k : feature.keySet()) if (!used.contains(k) && !k.startsWith("village house")) other.add(featureRow(k, k, false));
            if (!other.isEmpty()) out.add(featureSection("Other", other));
            out.addAll(villageHouses());                        // at the very bottom (the user, 2026-12-06)
            return out;
        }

        /** "minecraft:village_plains" -> "village plains"; other namespaces kept. */
        private static String pretty(String id) {
            String s = id.startsWith("minecraft:") ? id.substring(10) : id;
            return s.replace('_', ' ');
        }

        static final int BAR = 20;

        /** The table as text lines, bars of '#' (plain ASCII, for logs and consoles). */
        public List<String> report(String title) {
            return lines(title, '#', '.');
        }

        /** The table as text lines with block bars (for a UTF-8 file). */
        public List<String> text(String title) {
            return lines(title, '█', '░');
        }

        private List<String> lines(String title, char full, char empty) {
            List<String> out = new ArrayList<>();
            String[] t = title.split("\n");                     // a heading, then any details under it
            out.add(t[0]);
            out.add("=".repeat(Math.min(100, t[0].length())));
            for (int i = 1; i < t.length; i++) out.add(t[i]);
            for (Section s : sections()) {
                double max = 0;
                for (Row r : s.rows()) max = Math.max(max, r.main());
                out.add("");
                String head = String.format(Locale.ROOT, "%s (%s)", s.title().toUpperCase(Locale.ROOT), countText(s));
                out.add(String.format(Locale.ROOT, "%-34s %-31s %15s %20s", head, s.mainHead(), s.secondHead(), s.thirdHead()));
                out.add("-".repeat(34 + 1 + 31 + 1 + 15 + 1 + 20));
                for (Row r : s.rows()) {
                    double scale = s.scaleToMax() ? Math.max(max, 1e-9) : 100;
                    int n = (int) Math.round(BAR * Math.min(1, r.main() / scale));
                    if (n == 0 && r.main() > 0) n = 1;          // a sliver for anything there at all
                    String bar = String.valueOf(full).repeat(n) + String.valueOf(empty).repeat(BAR - n);
                    String main = s.scaleToMax() ? String.format(Locale.ROOT, "%6.2f %%", r.main()) : String.format(Locale.ROOT, "%4.0f %%", r.main());
                    out.add(String.format(Locale.ROOT, "  %-32s %s  %-8s %15s %20s", r.label(), bar, main,
                        fmt(s.secondFmt(), r.second()), fmt(s.thirdFmt(), r.third())).stripTrailing());
                }
            }
            return out;
        }

        /** The table as a page: the same sections, bars in one blue, hover for exact numbers; light and dark. */
        public String html(String title) {
            StringBuilder b = new StringBuilder();
            b.append("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\"><title>").append(esc(title.split("\n")[0])).append("</title>\n<style>\n")
             .append(":root{--surface:#ffffff;--page:#f9f9f9;--ink:#191919;--ink2:#666666;--grid:#e7e7e7;--track:#efefef;--bar:#257de0}\n")
             .append("@media (prefers-color-scheme: dark){:root{--surface:#191919;--page:#0b0b0b;--ink:#efefef;--ink2:#9c9c9c;--grid:#303030;--track:#262626;--bar:#338ced}}\n")
             .append("body{margin:0;background:var(--page);color:var(--ink);font:14px/1.4 system-ui,-apple-system,'Segoe UI',sans-serif}\n")
             .append("main{max-width:860px;margin:0 auto;padding:28px 20px 48px}\n")
             .append("h1{font-size:20px;font-weight:600;margin:0 0 4px}.sub{color:var(--ink2);margin:0 0 20px}\n")
             .append("section{background:var(--surface);border-radius:10px;padding:16px 20px 12px;margin:0 0 16px;box-shadow:0 1px 2px rgba(0,0,0,.06)}\n")
             .append("h2{font-size:15px;font-weight:600;margin:0 0 10px}h2 span{color:var(--ink2);font-weight:400}\n")
             .append("table{width:100%;border-collapse:collapse;font-variant-numeric:tabular-nums}\n")
             .append("th{color:var(--ink2);font-weight:400;font-size:12px;text-align:left;padding:0 8px 6px 0;border-bottom:1px solid var(--grid)}\n")
             .append("th.n,td.n{text-align:right;white-space:nowrap}td{padding:4px 8px 4px 0;border-bottom:1px solid var(--grid)}tr:last-child td{border-bottom:0}\n")
             .append("td.l{width:34%}tr.sub td.l{padding-left:18px;color:var(--ink2)}\n")
             .append("td.b{width:34%}.track{height:10px;background:var(--track);border-radius:0 4px 4px 0}\n")
             .append(".fill{height:10px;background:var(--bar);border-radius:0 4px 4px 0;min-width:2px}.zero .fill{min-width:0}\n")
             .append("tr:hover td{background:color-mix(in srgb,var(--bar) 8%,transparent)}\n")
             .append("</style></head><body><main>\n<h1>").append(esc(title.split("\n")[0])).append("</h1>\n")
             .append("<p class=\"sub\">").append(esc(title.contains("\n") ? title.substring(title.indexOf('\n') + 1) : "").replace("\n", "<br>"))
             .append(title.contains("\n") ? "<br>" : "").append("Hover a row for exact numbers. Bars: share of the area (biomes, scaled to the largest) or share of samples with at least one. ")
             .append("Last column: the mean over only the samples that have it (biomes: their share of the area there). ")
             .append("Village houses, at the bottom, count per village of that kind instead of per sample.</p>\n");
            for (Section s : sections()) {
                double max = 0;
                for (Row r : s.rows()) max = Math.max(max, r.main());
                double scale = s.scaleToMax() ? Math.max(max, 1e-9) : 100;
                b.append("<section><h2>").append(esc(s.title())).append(" <span>(").append(esc(countText(s))).append(")</span></h2>\n<table><thead><tr><th></th><th>")
                 .append(esc(s.mainHead())).append("</th><th class=\"n\"></th><th class=\"n\">").append(esc(s.secondHead()))
                 .append("</th><th class=\"n\">").append(esc(s.thirdHead())).append("</th></tr></thead><tbody>\n");
                for (Row r : s.rows()) {
                    double w = 100 * Math.min(1, r.main() / scale);
                    String main = s.scaleToMax() ? String.format(Locale.ROOT, "%.2f %%", r.main()) : String.format(Locale.ROOT, "%.0f %%", r.main());
                    b.append("<tr").append(r.sub() ? " class=\"sub\"" : "").append(" title=\"").append(esc(r.tip())).append("\"><td class=\"l\">")
                     .append(esc(r.label().trim())).append("</td><td class=\"b\"><div class=\"track").append(r.main() > 0 ? "" : " zero")
                     .append("\"><div class=\"fill\" style=\"width:").append(String.format(Locale.ROOT, "%.2f", w)).append("%\"></div></div></td><td class=\"n\">")
                     .append(main).append("</td><td class=\"n\">").append(fmt(s.secondFmt(), r.second()))
                     .append("</td><td class=\"n\">").append(fmt(s.thirdFmt(), r.third())).append("</td></tr>\n");
                }
                b.append("</tbody></table></section>\n");
            }
            b.append("</main></body></html>\n");
            return b.toString();
        }

        private static String esc(String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
        }

        public String csv() {
            // *_where_present: over only the samples that have it (empty if none does)
            StringBuilder sb = new StringBuilder("section,name,mean_area_percent,area_percent_where_present,samples_percent,mean_count,mean_count_where_present,samples\n");
            for (Map.Entry<String, double[]> e : biome.entrySet()) {
                double[] v = e.getValue();
                sb.append(String.format(Locale.ROOT, "biome,%s,%.4f,%s,%.2f,,,%d%n", e.getKey(), 100 * v[0] / Math.max(1, biomeSamples),
                    v[1] > 0 ? String.format(Locale.ROOT, "%.4f", 100 * v[0] / v[1]) : "", 100 * v[1] / Math.max(1, biomeSamples), biomeSamples));
            }
            for (Map.Entry<String, long[]> e : feature.entrySet()) {
                long[] v = e.getValue();
                if (e.getKey().startsWith("village house in: ") || e.getKey().startsWith("village house variant in: ")) continue;
                if (e.getKey().startsWith("village house variant: ")) {
                    // per village of that kind that recorded variants; name: kind: type: variant
                    String[] p = e.getKey().substring(23).split(": ", 3);
                    long villages = variantVillageCount.getOrDefault(p[0], 0L), with = f("village house variant in: " + p[0] + ": " + p[1] + ": " + p[2])[0];
                    if (villages == 0) continue;
                    sb.append(String.format(Locale.ROOT, "village house variant,\"%s: %s: %s\",,,%.2f,%.4f,%s,%d%n", p[0], p[1], p[2], 100.0 * with / villages,
                        (double) v[0] / villages, with > 0 ? String.format(Locale.ROOT, "%.4f", (double) v[0] / with) : "", villages));
                    continue;
                }
                if (e.getKey().startsWith("village house: ")) {
                    // per village of that kind, not per sample: samples_percent is villages with one, samples the villages
                    String[] p = e.getKey().substring(15).split(": ", 2);
                    long villages = villageCount.getOrDefault(p[0], 0L), with = f("village house in: " + p[0] + ": " + p[1])[0];
                    if (villages == 0) continue;
                    sb.append(String.format(Locale.ROOT, "village house,\"%s: %s\",,,%.2f,%.4f,%s,%d%n", p[0], p[1], 100.0 * with / villages,
                        (double) v[0] / villages, with > 0 ? String.format(Locale.ROOT, "%.4f", (double) v[0] / with) : "", villages));
                    continue;
                }
                long n = v[2] > 0 ? v[2] : featureSamples;   // the samples that measured it
                sb.append(String.format(Locale.ROOT, "feature,\"%s\",,,%.2f,%.4f,%s,%d%n", e.getKey(), 100.0 * v[1] / Math.max(1, n),
                    (double) v[0] / Math.max(1, n), v[1] > 0 ? String.format(Locale.ROOT, "%.4f", (double) v[0] / v[1]) : "", n));
            }
            return sb.toString();
        }
    }
}
