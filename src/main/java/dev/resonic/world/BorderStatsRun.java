package dev.resonic.world;

import core.terrain.BorderStats;
import core.terrain.ParamMap;
import core.terrain.WorldModel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

/**
 * What a small world border holds (the user, 2026-12-05: how often biomes
 * and structures show up inside a 2600 or 3000 block border). An external
 * tool, run by the self-check server only (no in-game command: the user,
 * 2026-12-05, "let it be only an external tool").
 *
 * USAGE (never while the game runs; quote the comma argument in PowerShell):
 *   .\gradlew.bat runServer -Pselfcheck=1 "-Pborderstats=3000,20" -q
 *   -Pborderstats=border,samples[,range[,seed[,step]]]
 *     border   side of the square, blocks (a world border of that size)
 *     samples  how many samples in all
 *     range    0 (default): each square centred on its world's 0 0, where a
 *              new world spawns; over 0: on a random inland spot within that
 *              many blocks of it
 *     seed     base seed (default 1); sample k's seed follows from it, the
 *              border, the range and k (sampleSeed), not from the server's
 *              world, so run-selfcheck\world may be deleted between runs
 *     step     biome spacing, blocks (default 16): one surface biome per
 *              step x step square, read at its middle (as cubiomes measures
 *              every few blocks); 32 reads a quarter as many. Only the biome
 *              shares change with it (structures and features are found whole)
 *     vanilla  (the word, anywhere in the list) the same seeds on vanilla's
 *              default overworld instead, each square centred on that world's
 *              spawn: surface biomes and structures only, to compare with
 *              Resonic's. Files end in -vanilla:
 *              .\gradlew.bat runServer -Pselfcheck=1 "-Pborderstats=2600,100,0,1,32,vanilla" -q
 * At the bottom: per village kind, its house types (from each counted
 * village's jigsaw pieces): the share of villages with one, the mean per
 * village and the mean where present. Samples kept before this have none.
 * WHILE IT RUNS each sample adds a line to the log (its seed, and how many
 * villages, volcanoes, impact craters and deltas it had), and the table so
 * far is rewritten after every sample to
 *   run-selfcheck\borderstats\<border>[-r<range>]-s<seed>[-b<step>].html (a page:
 *   sections with bars, hover for exact numbers), .txt (the same as text) and .csv.
 * STOPPING AND GOING ON: stop the run any time (Ctrl+C, or close it); every
 * finished sample is kept in ...\<same name>.samples. The same command again
 * reads them back and goes on with the next sample; a larger sample count
 * adds to them. Delete the .samples file to start over.
 *
 * Each sample is a world of its own seed with the server world's generator
 * and Resonic settings (a new world's: run-selfcheck's resonic.json), placed
 * as a new world is (WorldModels.NEW_WORLD_ORIGIN: 0 0 moved onto a random
 * inland spot, where the spawn is). It reports, generating no chunk:
 *   biomes:     per surface biome, its mean share of the square and the share
 *               of samples holding it: vanilla's biome table on Resonic's
 *               climate at the surface (depth 0, so never a cave biome), one
 *               point per step x step square (as the /resonic map biome layer);
 *   structures: per vanilla structure (and any datapack's), the share of
 *               samples with at least one and the mean count. Found as the
 *               game finds them: each structure set's placement (spacing,
 *               frequency, exclusion zones, stronghold rings, Resonic's
 *               village moves) picks the chunks, the set's structure is chosen
 *               as ChunkGenerator.createStructures does, and Structure.generate
 *               (through StructureMover, as the mod's hook) decides whether it
 *               stands there (biome, height, jigsaw). It counts when the centre
 *               of its bounding box lies in the square;
 *   features:   Resonic's own volcanoes (by kind; active / young), meteorite
 *               impact craters (by meteorite; fresh) and river deltas (by
 *               kind), from core.terrain.BorderStats.features.
 * A sample's world is a RandomState made for its seed (RandomState.create
 * binds it to a WorldModel of that seed, WorldModels.get) and a structure
 * state for it (ChunkGeneratorStructureState.createForNormal); its model is
 * dropped after the sample (WorldModels.forget).
 * Without the game at all: core.terrain.BorderStats (biomes from core's
 * classifier, no vanilla structures).
 */
public final class BorderStatsRun {
    private BorderStatsRun() {}

    /** Biome spacing when none is given: one surface biome per 16 x 16 block square (at its middle). */
    public static final int DEFAULT_STEP = 16;

    /**
     * Sample k's seed: the same every time for (base seed, border, range, k),
     * so a stopped run goes on with the next samples.
     */
    static long sampleSeed(long base, int border, int range, int k) {
        return core.util.Hash.of(base ^ 0x42535441L, border, range, k);
    }

    /** Runs (or goes on with) the samples; every line goes to out. Returns the final table. */
    public static List<String> run(ServerLevel level, int border, int samples, int range, long base, int step, Consumer<String> out) throws Exception {
        return run(level, border, samples, range, base, step, false, out);
    }

    /**
     * As run, or (vanilla) for vanilla's own default overworld instead of
     * Resonic's: each sample is the same seed as in a Resonic run with the same
     * numbers, made with vanilla's noise settings and biome source (which the
     * mod leaves alone: its hooks act only on its own worlds), the square
     * centred on vanilla's world spawn (Climate.Sampler.findSpawnPosition, as a
     * new vanilla world places it, before the last few blocks' search for
     * grass), or (range) a random spot within range of it. Biomes are vanilla's
     * at the surface height (the generator's WORLD_SURFACE_WG). No Resonic
     * features. Files end in -vanilla (the user, 2026-12-06: "so I can compare both results").
     */
    public static List<String> run(ServerLevel level, int border, int samples, int range, long base, int step, boolean vanilla, Consumer<String> out) throws Exception {
        long t0 = System.nanoTime();
        ChunkGenerator gen = level.getChunkSource().getGenerator();
        if (!(gen instanceof NoiseBasedChunkGenerator noiseGen)) throw new IllegalStateException("not a noise generator: " + gen);
        NoiseGeneratorSettings ns = noiseGen.generatorSettings().value();
        var noises = level.registryAccess().lookupOrThrow(Registries.NOISE);
        var structureSets = level.registryAccess().lookupOrThrow(Registries.STRUCTURE_SET);
        Path dir = Path.of("borderstats").toAbsolutePath().normalize();   // the server's run folder (run-selfcheck)
        Files.createDirectories(dir);
        if (step < 1) throw new IllegalArgumentException("biome step must be at least 1 block");
        String name = border + (range > 0 ? "-r" + range : "") + "-s" + base + (step != DEFAULT_STEP ? "-b" + step : "") + (vanilla ? "-vanilla" : "");
        if (vanilla) return runVanilla(level, border, samples, range, base, step, dir, name, out, t0);
        Path saved = dir.resolve(name + ".samples"), txt = dir.resolve(name + ".txt"), csv = dir.resolve(name + ".csv"), html = dir.resolve(name + ".html");
        BorderStats.Table table = new BorderStats.Table();
        int done = 0;
        boolean[] anyBiomes = {false};

        // Samples kept by an earlier run with the same settings: read back, then go on from there.
        if (Files.exists(saved)) {
            for (String s : Files.readAllLines(saved, StandardCharsets.UTF_8)) {
                if (done >= samples) break;
                if (parse(s, table, anyBiomes)) done++;
            }
            out.accept(String.format(Locale.ROOT, "border stats: %d samples read back from %s; %s", done, saved,
                done >= samples ? "nothing left to do" : (samples - done) + " to go"));
        }
        out.accept("border stats: the table so far is rewritten after every sample to " + html + " (and .txt, .csv)");

        while (done < samples) {
            int k = done;
            long seed = sampleSeed(base, border, range, k);
            // Placed as a new world of that seed would be: 0 0 (the spawn) moved onto inland land.
            RandomState rs;
            WorldModels.NEW_WORLD_ORIGIN.set(true);
            try {
                rs = RandomState.create(ns, noises, seed);
            } finally {
                WorldModels.NEW_WORLD_ORIGIN.set(false);
            }
            WorldModel m = ResonicChunkGenerator.modelOf(rs);
            if (m == null) throw new IllegalStateException("this dimension's RandomState is not Resonic's");
            ChunkGeneratorStructureState state = ChunkGeneratorStructureState.createForNormal(rs, seed, gen.getBiomeSource(), structureSets);
            try {
                int[] c = range > 0 ? BorderStats.landCentre(m, new java.util.Random(seed), range) : new int[] {0, 0};
                int x0 = c[0] - border / 2, z0 = c[1] - border / 2, x1 = x0 + border, z1 = z0 + border;
                ParamMap.BiomeLookup biomes = MapExport.biomeLookup(level, m);
                Map<String, Long> cells = new HashMap<>();
                long total = 0;
                if (biomes != null) {
                    for (int z = z0 + step / 2; z < z1; z += step) for (int x = x0 + step / 2; x < x1; x += step) {
                        cells.merge(biomes.biomeAt(x, z), 1L, Long::sum);
                        total++;
                    }
                }
                Map<String, Integer> f = new LinkedHashMap<>(BorderStats.features(m, x0, z0, x1, z1));
                Map<String, Integer> s = structures(level, gen, state, rs, x0, z0, x1, z1);
                for (Map.Entry<String, Integer> e : s.entrySet()) f.put(e.getKey().startsWith("village house") ? e.getKey() : "structure: " + e.getKey(), e.getValue());
                if (total > 0) { table.addBiomes(cells, total); anyBiomes[0] = true; }
                table.addFeatures(f);
                done = k + 1;
                // kept at once, so stopping loses at most the sample under way
                Files.writeString(saved, line(seed, c[0], c[1], total, cells, f) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                writeReport(txt, csv, html, table, title(border, range, base, step, done, samples, anyBiomes[0]));
                out.accept(String.format(Locale.ROOT, "border stats: sample %d/%d, seed %d, centre %d %d: %d villages, %d volcanoes, %d impact craters, %d deltas (%.0f s)",
                    k + 1, samples, seed, c[0], c[1], villages(f), f.getOrDefault("volcano: any", 0), f.getOrDefault("impact crater: any", 0),
                    f.getOrDefault("river delta: any", 0), (System.nanoTime() - t0) / 1e9));
            } finally {
                // free the sample's model, its regions and its plate world (PlateWorld.of keeps those forever)
                WorldModels.forget(seed, ns.noiseSettings().minY(), ns.noiseSettings().height());
                BorderStats.forgetPlateWorld(m.settings);
            }
            // memory after the sample, so a long run shows it is not growing (it ran out at about 13 samples once)
            System.gc();
            Runtime rt = Runtime.getRuntime();
            out.accept(String.format(Locale.ROOT, "border stats: memory in use after sample %d: %d of %d MB", k + 1,
                (rt.totalMemory() - rt.freeMemory()) >> 20, rt.maxMemory() >> 20));
        }
        String title = title(border, range, base, step, done, samples, anyBiomes[0]);
        List<String> lines = table.report(title);
        for (String line : lines) out.accept(line);
        writeReport(txt, csv, html, table, title);
        out.accept("Written: " + html + " (open it in a browser), and .txt and .csv beside it");
        return lines;
    }

    private static String title(int border, int range, long base, int step, int done, int samples, boolean anyBiomes) {
        return BorderStats.runTitle(border, range, base, step, done, samples, anyBiomes);
    }

    /** run for vanilla's default overworld (see run). */
    private static List<String> runVanilla(ServerLevel level, int border, int samples, int range, long base, int step, Path dir, String name,
                                           Consumer<String> out, long t0) throws Exception {
        var reg = level.registryAccess();
        Holder<NoiseGeneratorSettings> nsHolder = reg.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var biomeSource = net.minecraft.world.level.biome.MultiNoiseBiomeSource.createFromPreset(
            reg.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST).getOrThrow(net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists.OVERWORLD));
        NoiseBasedChunkGenerator vgen = new NoiseBasedChunkGenerator(biomeSource, nsHolder);
        var noises = reg.lookupOrThrow(Registries.NOISE);
        var structureSets = reg.lookupOrThrow(Registries.STRUCTURE_SET);
        Path saved = dir.resolve(name + ".samples"), txt = dir.resolve(name + ".txt"), csv = dir.resolve(name + ".csv"), html = dir.resolve(name + ".html");
        BorderStats.Table table = new BorderStats.Table();
        int done = 0;
        boolean[] anyBiomes = {false};
        if (Files.exists(saved)) {
            for (String s : Files.readAllLines(saved, StandardCharsets.UTF_8)) {
                if (done >= samples) break;
                if (parse(s, table, anyBiomes)) done++;
            }
            out.accept(String.format(Locale.ROOT, "border stats (vanilla): %d samples read back from %s; %s", done, saved,
                done >= samples ? "nothing left to do" : (samples - done) + " to go"));
        }
        out.accept("border stats (vanilla): the table so far is rewritten after every sample to " + html + " (and .txt, .csv)");
        while (done < samples) {
            int k = done;
            long seed = sampleSeed(base, border, range, k);                   // the same seeds as the Resonic run with these numbers
            RandomState rs = RandomState.create(nsHolder.value(), noises, seed);
            if (ResonicChunkGenerator.modelOf(rs) != null) throw new IllegalStateException("vanilla's noise settings are bound to Resonic here");
            ChunkGeneratorStructureState state = ChunkGeneratorStructureState.createForNormal(rs, seed, biomeSource, structureSets);
            BlockPos spawn = rs.sampler().findSpawnPosition();
            int cx = spawn.getX(), cz = spawn.getZ();
            if (range > 0) {
                java.util.Random r = new java.util.Random(seed);
                cx += r.nextInt(2 * range + 1) - range;
                cz += r.nextInt(2 * range + 1) - range;
            }
            int x0 = cx - border / 2, z0 = cz - border / 2, x1 = x0 + border, z1 = z0 + border;
            Map<String, Long> cells = new HashMap<>();
            long total = 0;
            for (int z = z0 + step / 2; z < z1; z += step) for (int x = x0 + step / 2; x < x1; x += step) {
                int y = vgen.getBaseHeight(x, z, net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG, level, rs);
                Holder<Biome> b = biomeSource.getNoiseBiome(net.minecraft.core.QuartPos.fromBlock(x), net.minecraft.core.QuartPos.fromBlock(y),
                    net.minecraft.core.QuartPos.fromBlock(z), rs.sampler());
                cells.merge(b.unwrapKey().map(key -> key.identifier().toString()).orElse("?"), 1L, Long::sum);
                total++;
            }
            Map<String, Integer> f = new LinkedHashMap<>();
            // vanilla's village sites: placements asked without a state would take Resonic's last one (VillageSites)
            final int bx0 = x0, bz0 = z0, bx1 = x1, bz1 = z1;
            for (Map.Entry<String, Integer> e : VillageSites.vanillaSites(() -> structures(level, vgen, state, rs, bx0, bz0, bx1, bz1)).entrySet()) f.put(e.getKey().startsWith("village house") ? e.getKey() : "structure: " + e.getKey(), e.getValue());
            table.addBiomes(cells, total);
            anyBiomes[0] = true;
            table.addFeatures(f);
            done = k + 1;
            Files.writeString(saved, line(seed, cx, cz, total, cells, f) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            writeReport(txt, csv, html, table, BorderStats.runTitle(border, range, base, step, done, samples, true, true));
            out.accept(String.format(Locale.ROOT, "border stats (vanilla): sample %d/%d, seed %d, spawn %d %d: %d villages (%.0f s)",
                k + 1, samples, seed, spawn.getX(), spawn.getZ(), villages(f), (System.nanoTime() - t0) / 1e9));
        }
        String title = BorderStats.runTitle(border, range, base, step, done, samples, true, true);
        List<String> lines = table.report(title);
        for (String line : lines) out.accept(line);
        writeReport(txt, csv, html, table, title);
        out.accept("Written: " + html + " (open it in a browser), and .txt and .csv beside it");
        return lines;
    }

    private static void writeReport(Path txt, Path csv, Path html, BorderStats.Table table, String title) throws java.io.IOException {
        Files.writeString(txt, String.join(System.lineSeparator(), table.text(title)) + System.lineSeparator(), StandardCharsets.UTF_8);
        Files.writeString(csv, table.csv(), StandardCharsets.UTF_8);
        Files.writeString(html, table.html(title), StandardCharsets.UTF_8);
    }

    private static int villages(Map<String, Integer> f) {
        int n = 0;
        for (Map.Entry<String, Integer> e : f.entrySet()) if (e.getKey().startsWith("structure: minecraft:village_")) n += e.getValue();
        return n;
    }

    /** A sample as a line: seed|x|z|cells|biome=n;..|feature=n;.. (no name holds | ; or =). */
    private static String line(long seed, int x, int z, long cells, Map<String, Long> biomes, Map<String, Integer> features) {
        StringBuilder sb = new StringBuilder().append(seed).append('|').append(x).append('|').append(z).append('|').append(cells).append('|');
        biomes.forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
        sb.append('|');
        features.forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
        return sb.toString();
    }

    /** Reads a kept sample into the table; false if the line is not one (a line cut short when the run was stopped). */
    private static boolean parse(String s, BorderStats.Table table, boolean[] anyBiomes) {
        if (!table.addLine(s)) return false;
        if (table.hasBiomes()) anyBiomes[0] = true;
        return true;
    }

    /**
     * Structures that would stand in the box [x0, x1) x [z0, z1): structure
     * id to count, every structure of the world's sets listed (0 if none).
     * Generates no chunk; works off the server thread (as worldgen does).
     */
    public static Map<String, Integer> structures(ServerLevel level, ChunkGenerator gen, ChunkGeneratorStructureState state, RandomState rs,
                                                  int x0, int z0, int x1, int z1) {
        long seed = state.getLevelSeed();
        Map<String, Integer> out = new TreeMap<>();
        // Candidate chunks a little past the square: a start can be moved (StructureMover) or reach in.
        int pad = 64;
        int cx0 = (x0 - pad) >> 4, cz0 = (z0 - pad) >> 4, cx1 = (x1 - 1 + pad) >> 4, cz1 = (z1 - 1 + pad) >> 4;
        for (Holder<StructureSet> set : state.possibleStructureSets()) {
            StructurePlacement p = set.value().placement();
            List<StructureSet.StructureSelectionEntry> entries = set.value().structures();
            for (StructureSet.StructureSelectionEntry e : entries) out.putIfAbsent(name(e.structure()), 0);
            List<ChunkPos> cand = new ArrayList<>();
            if (p instanceof RandomSpreadStructurePlacement rp) {
                int sp = rp.spacing();
                for (int gz = Math.floorDiv(cz0, sp); gz <= Math.floorDiv(cz1, sp); gz++) {
                    for (int gx = Math.floorDiv(cx0, sp); gx <= Math.floorDiv(cx1, sp); gx++) {
                        // Resonic's flat-village site when it moves one (VillageSites), else vanilla's
                        ChunkPos c = VillageSites.siteFor(rp, state, gx * sp, gz * sp);
                        if (c == null) c = rp.getPotentialStructureChunk(seed, gx * sp, gz * sp);
                        if (c.x >= cx0 && c.x <= cx1 && c.z >= cz0 && c.z <= cz1) cand.add(c);
                    }
                }
            } else if (p instanceof ConcentricRingsStructurePlacement cp) {
                for (ChunkPos c : state.getRingPositionsFor(cp)) if (c.x >= cx0 && c.x <= cx1 && c.z >= cz0 && c.z <= cz1) cand.add(c);
            } else {
                // an unknown placement type (a mod's): test every chunk
                for (int cz = cz0; cz <= cz1; cz++) for (int cx = cx0; cx <= cx1; cx++) cand.add(new ChunkPos(cx, cz));
            }
            for (ChunkPos c : cand) {
                if (!p.isStructureChunk(state, c.x, c.z)) continue;
                Found f = tryChunk(level, gen, rs, seed, entries, c);
                if (f == null) continue;
                BlockPos m = f.start().getBoundingBox().getCenter();
                if (m.getX() < x0 || m.getX() >= x1 || m.getZ() < z0 || m.getZ() >= z1) continue;
                out.merge(f.id(), 1, Integer::sum);
                if (f.id().startsWith("minecraft:village_")) houses(f, out);
            }
        }
        return out;
    }

    /** A house's jigsaw template: village/<kind>/[zombie/]houses/<kind>_<type>_<n>. */
    private static final java.util.regex.Pattern HOUSE = java.util.regex.Pattern.compile("village/([a-z]+)/(?:zombie/)?houses/([a-z0-9_]+)");

    /**
     * Adds a village's houses to out by type (the user, 2026-12-06: "the mean
     * number of houses of a certain type in a village"): rows
     * "village house: <kind>: <type>" (houses of that type) and
     * "village house in: <kind>: <type>" (1: the village has one). A type is
     * the template's name less the village kind and the variant number
     * (plains_weaponsmith_1 -> weaponsmith); zombie villages' houses count as
     * their kind's. Streets, the centre, decorations and farms' crops are not
     * houses; farms and pens in the houses pool are. Rows "village house
     * variant: <kind>: <type>_<n>" (and "variant in") count each template
     * (medium_house_1, medium_house_2, ...) on its own.
     */
    private static void houses(Found f, Map<String, Integer> out) {
        String kind = f.id().substring("minecraft:village_".length());
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (var piece : f.start().getPieces()) {
            if (!(piece instanceof net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece pe)) continue;
            java.util.regex.Matcher m = HOUSE.matcher(pe.getElement().toString());
            if (!m.find()) continue;
            String type = m.group(2).replaceFirst("^" + m.group(1) + "_", "").replaceFirst("_\\d+$", "");
            // The plains' two libraries apart (the user, 2026-12-07: "show them separate"): big (library_1) and small (library_2).
            if (kind.equals("plains") && type.equals("library")) type = m.group(2).endsWith("_2") ? "library small" : "library big";
            out.merge("village house: " + kind + ": " + type, 1, Integer::sum);
            if (seen.add(type)) out.merge("village house in: " + kind + ": " + type, 1, Integer::sum);
            // each variant too, under its type (the user, 2026-12-08: "split every single village house ... like, each single medium house")
            String variant = type + ": " + m.group(2).replaceFirst("^" + m.group(1) + "_", "");   // medium_house: medium_house_2
            out.merge("village house variant: " + kind + ": " + variant, 1, Integer::sum);
            if (seen.add("#" + variant)) out.merge("village house variant in: " + kind + ": " + variant, 1, Integer::sum);
        }
    }

    private record Found(String id, StructureStart start) {}

    /** As ChunkGenerator.createStructures for one chunk of a set: the start built there, or null. */
    private static Found tryChunk(ServerLevel level, ChunkGenerator gen, RandomState rs, long seed,
                                           List<StructureSet.StructureSelectionEntry> entries, ChunkPos c) {
        if (entries.size() == 1) return build(level, gen, rs, seed, entries.get(0), c);
        List<StructureSet.StructureSelectionEntry> list = new ArrayList<>(entries);
        WorldgenRandom r = new WorldgenRandom(new LegacyRandomSource(0L));
        r.setLargeFeatureSeed(seed, c.x, c.z);
        int total = 0;
        for (StructureSet.StructureSelectionEntry e : list) total += e.weight();
        while (!list.isEmpty()) {
            int j = r.nextInt(total), k = 0;
            for (StructureSet.StructureSelectionEntry e : list) {
                j -= e.weight();
                if (j < 0) break;
                k++;
            }
            StructureSet.StructureSelectionEntry e = list.get(k);
            Found s = build(level, gen, rs, seed, e, c);
            if (s != null) return s;
            list.remove(k);
            total -= e.weight();
        }
        return null;
    }

    private static Found build(ServerLevel level, ChunkGenerator gen, RandomState rs, long seed, StructureSet.StructureSelectionEntry e, ChunkPos c) {
        Structure st = e.structure().value();
        java.util.function.Predicate<Holder<Biome>> valid = st.biomes()::contains;
        StructureStart s = StructureMover.generate(st, e.structure(), level.dimension(), level.registryAccess(), gen, gen.getBiomeSource(), rs,
            level.getStructureManager(), seed, c, 0, level, valid);
        return s.isValid() ? new Found(name(e.structure()), s) : null;
    }

    private static String name(Holder<Structure> h) {
        return h.unwrapKey().map(k -> k.identifier().toString()).orElse("?");
    }

}
