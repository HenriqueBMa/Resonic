package dev.resonic.world;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;

/**
 * Biome palettes (the user, 2026-12-11, with Terralith: "terralith adds too
 * many biomes and it looks kinda weird with most of them being so small and
 * mixed ... for each biome, block or allow its occurrence across a stretch of
 * land (just avoid removing all of a type of biome) ... 'Biome Palettes' that
 * paint parts of the map differently").
 *
 * The land biomes of the climate table are sorted into categories (forests,
 * deserts, mountain peaks ...: CATEGORIES, by the biomes' tags, then their
 * names). The land is cut into palette zones about sizeBlocks across with
 * irregular borders (zoneAt); in each zone every biome has a value from 0 to
 * 1, the same all over the zone; where it is ALLOW or more, the biome may
 * occur there; in each category the biome with the highest value may occur
 * too, so no category is ever without a biome. Where
 * the climate picks a biome that is not allowed there, one allowed biome of
 * its category takes its place, the same one all over that stretch of land:
 * of those allowed there, the one whose climate is most like its own (a
 * forest is only ever replaced by another forest). So each stretch of land
 * shows a few biomes of each kind, not all of them mixed. (Rejected: the
 * allowed biome nearest the climate at each point, as the table would pick
 * among them: where the climate varies it split one biome's land among all
 * the allowed ones, 18 biomes in a test area against 12 without palettes.)
 *
 * Only categories holding a biome a mod adds (Terralith's ...); with vanilla's
 * biomes alone there are none, and the climate's picks stand (the user,
 * 2026-12-13: a vanilla run had dark forest over a tenth of the land and no
 * plain forest at all).
 *
 * Left out (always as the climate picks them): oceans, rivers, beaches and
 * stony shores (Resonic's coasts and rivers choose them), caves and anything
 * only underground, mushroom fields, and categories of one biome.
 */
public final class BiomePalettes {
    /** A biome is allowed where its value is at least this (the user's suggestion: "all biomes above 0.8 being allowed"). */
    static final double ALLOW = 0.8;
    /** Palette borders wobble by up to this many blocks (in blobs about BORDER_BLOB across), not smooth curves. */
    static final double BORDER_WOBBLE = 24.0, BORDER_BLOB = 48.0;

    /**
     * A category: its name and biomes, in the table's order; order[i] lists
     * the others, those whose climate is most like biome i's first
     * (climateDistance).
     */
    public record Category(String name, List<Holder<Biome>> biomes, long[] seeds, int[][] order) {}

    /**
     * Categories, first match wins: name, tags (c: conventional tags, as
     * Fabric API and Terralith give them; "minecraft:" for vanilla's own),
     * words in the biome's name. Each is split by the biome's own climate
     * (climateClass: snowy, cool, temperate, hot and dry, hot and wet), so a
     * snowy forest is never replaced by a green one, nor a meadow by desert
     * spires (both "mountain slopes" by their tags).
     */
    static final String[][] CATEGORIES = {
        {"Volcanic", "", "volcan caldera basalt ashen yellowstone"},
        {"Sky islands", "", "skylands islands"},
        {"Windswept", "c:is_windswept", "windswept"},
        {"Mountain peaks", "c:is_mountain/peak", "peak summit"},
        {"Mountain slopes", "c:is_mountain/slope", "slope alpine cliff spire mountain"},
        {"Badlands and canyons", "c:is_badlands minecraft:is_badlands", "mesa badlands canyon"},
        {"Deserts", "c:is_desert", "desert dune sands oasis"},
        {"Savannas", "c:is_savanna minecraft:is_savanna", "savanna"},
        {"Jungles", "c:is_jungle minecraft:is_jungle", "jungle rainforest"},
        {"Swamps and marshes", "c:is_swamp", "swamp marsh bog fen"},
        {"Highlands and plateaus", "c:is_plateau", "highland plateau"},
        {"Taigas", "c:is_taiga minecraft:is_taiga c:is_tree/coniferous", "taiga boreal"},
        {"Forests", "c:is_forest minecraft:is_forest c:is_tree/deciduous", "forest grove wood"},
        {"Plains and shrublands", "c:is_plains", "plain shrub steppe lowland valley meadow field clearing brush"},
        {"Other land", "", ""},
    };

    /** Never in a palette: tags and name words. */
    static final String[] EXEMPT_TAGS = {"c:is_ocean", "c:is_river", "c:is_beach", "c:is_stony_shores", "c:is_cave", "c:is_underground", "c:is_mushroom",
        "c:is_aquatic", "minecraft:is_ocean", "minecraft:is_deep_ocean", "minecraft:is_river", "minecraft:is_beach"};
    static final String[] EXEMPT_WORDS = {"ocean", "river", "beach", "shore", "cave", "deep_dark", "mushroom"};

    final long seed;
    final double size;
    final Climate.ParameterList<Holder<Biome>> table;
    public final List<Category> categories = new ArrayList<>();
    /** Category of each biome (index into categories); absent = not in a palette. */
    final Map<Holder<Biome>, Integer> categoryOf = new IdentityHashMap<>();
    final Map<Holder<Biome>, Integer> indexInCategory = new IdentityHashMap<>();

    public BiomePalettes(long seed, double sizeBlocks, Climate.ParameterList<Holder<Biome>> table) {
        this.seed = seed;
        this.size = sizeBlocks;
        this.table = table;
        // Biomes in the table's order (deterministic), each once.
        Map<Holder<Biome>, Boolean> surface = new LinkedHashMap<>();
        for (var p : table.values()) {
            Climate.Parameter d = p.getFirst().depth();
            boolean atSurface = d.min() <= 0 && d.max() >= 0;
            surface.merge(p.getSecond(), atSurface, Boolean::logicalOr);
        }
        Map<String, List<Holder<Biome>>> byName = new LinkedHashMap<>();
        for (var e : surface.entrySet()) {
            Holder<Biome> b = e.getKey();
            if (!e.getValue() || exempt(b)) continue;
            String cat = categoryName(b);
            byName.computeIfAbsent(cat, k -> new ArrayList<>()).add(b);
        }
        for (var e : byName.entrySet()) {
            List<Holder<Biome>> bs = e.getValue();
            if (bs.size() < 2) continue;                       // one biome: nothing to choose
            // Only kinds with a modded biome (the user, 2026-12-13: "i dont want biome pallets for vanilla,
            // only for modded ... like terralith"): vanilla's own biomes keep vanilla's mix, as it is.
            if (bs.stream().allMatch(b -> name(b).startsWith("minecraft:"))) continue;
            long[] seeds = new long[bs.size()];
            for (int i = 0; i < bs.size(); i++) {
                seeds[i] = core.util.Hash.of(seed, 0x50414C45L, name(bs.get(i)).hashCode());
                categoryOf.put(bs.get(i), categories.size());
                indexInCategory.put(bs.get(i), i);
            }
            int n = bs.size();
            List<List<Climate.ParameterPoint>> pts = new ArrayList<>();
            for (Holder<Biome> b : bs) {
                List<Climate.ParameterPoint> l = new ArrayList<>();
                for (var p : table.values()) if (p.getSecond() == b && p.getFirst().depth().min() <= 0 && p.getFirst().depth().max() >= 0) l.add(p.getFirst());
                pts.add(l);
            }
            double[][] dist = new double[n][n];
            for (int i = 0; i < n; i++) for (int j = i + 1; j < n; j++) dist[i][j] = dist[j][i] = climateDistance(pts.get(i), pts.get(j));
            int[][] order = new int[n][];
            for (int i = 0; i < n; i++) {
                final int fi = i;
                order[i] = java.util.stream.IntStream.range(0, n).filter(j -> j != fi).boxed()
                    .sorted(java.util.Comparator.<Integer>comparingDouble(j -> dist[fi][j]).thenComparingInt(j -> j)).mapToInt(Integer::intValue).toArray();
            }
            categories.add(new Category(e.getKey(), List.copyOf(bs), seeds, order));
        }
    }

    /** The biome at block (x, z) where the climate table picks `picked` there. */
    public Holder<Biome> apply(Holder<Biome> picked, int x, int z) {
        Integer c = categoryOf.get(picked);
        if (c == null) return picked;
        BitSet allowed = allowedAt(c, x, z);
        int i = indexInCategory.get(picked);
        if (allowed.get(i)) return picked;
        Category cat = categories.get(c);
        for (int j : cat.order()[i]) if (allowed.get(j)) return cat.biomes().get(j);
        return picked;                                            // (never: one is always allowed)
    }

    /**
     * How unlike two biomes' climates are: the least, over their points in
     * the table (at the surface), of the squared gaps between their ranges of
     * temperature, humidity, continentalness, erosion and weirdness.
     */
    static double climateDistance(List<Climate.ParameterPoint> a, List<Climate.ParameterPoint> b) {
        double best = Double.MAX_VALUE;
        for (Climate.ParameterPoint p : a)
            for (Climate.ParameterPoint q : b) {
                double d = sq(p.temperature().distance(q.temperature())) + sq(p.humidity().distance(q.humidity()))
                    + sq(p.continentalness().distance(q.continentalness())) + sq(p.erosion().distance(q.erosion()))
                    + sq(p.weirdness().distance(q.weirdness()));
                if (d < best) best = d;
            }
        return best;
    }

    private static double sq(long v) {
        return (double) v * v;
    }

    /** The biome at block (x, z) for climate target t (the table's pick, then the palette). */
    public Holder<Biome> pick(Climate.TargetPoint t, int x, int z) {
        return apply(table.findValue(t), x, z);
    }

    /** The last answer of allowedAt on this thread (a chunk asks for the same column at every height): {x, z, c} and the set. */
    private final ThreadLocal<Object[]> last = ThreadLocal.withInitial(() -> new Object[] {Integer.MIN_VALUE, 0, -1, null});

    /** Which biomes of category c may occur at block (x, z). */
    public BitSet allowedAt(int c, int x, int z) {
        Object[] l = last.get();
        if ((int) l[0] == x && (int) l[1] == z && (int) l[2] == c) return (BitSet) l[3];
        BitSet a = allowedIn(c, zoneAt(x, z));
        l[0] = x; l[1] = z; l[2] = c; l[3] = a;
        return a;
    }

    /**
     * Which biomes of category c may occur in the zone with seed zone: each
     * biome's value there (0 .. 1, the same all over the zone) at least
     * ALLOW, and the highest.
     */
    BitSet allowedIn(int c, long zone) {
        Category cat = categories.get(c);
        int n = cat.biomes().size();
        BitSet allowed = new BitSet(n);
        int best = 0;
        double bestV = -1;
        for (int i = 0; i < n; i++) {
            double v = value(zone, cat.seeds()[i]);
            if (v >= ALLOW) allowed.set(i);
            if (v > bestV) { bestV = v; best = i; }
        }
        allowed.set(best);
        return allowed;
    }

    /** A biome's value (0 .. 1) in a zone. */
    static double value(long zone, long biomeSeed) {
        return (core.util.Hash.of(zone, biomeSeed) >>> 11) * 0x1.0p-53;
    }

    /**
     * The palette zone at block (x, z), as its seed: the land is cut into
     * zones about size blocks across (cells of a jittered grid, the nearest
     * cell point wins), their borders bent by ZONE_WARP of the size on a
     * large scale and wobbling by BORDER_WOBBLE blocks in blobs about
     * BORDER_BLOB across, so they are not straight lines. (Rejected: a value
     * field for each biome changing over the land, its own noise each: with a
     * dozen biomes in a category their borders crossed every hundred or so
     * blocks, and a small test area showed 12 biomes against 6 without.)
     */
    public long zoneAt(int x, int z) {
        double wx = x + ZONE_WARP * size * core.util.Noise.fbm(seed + 0x5043L, x / size, z / size, 2)
            + BORDER_WOBBLE * core.util.Noise.fbm(seed + 0x5041L, x / BORDER_BLOB, z / BORDER_BLOB, 2);
        double wz = z + ZONE_WARP * size * core.util.Noise.fbm(seed + 0x5044L, x / size, z / size, 2)
            + BORDER_WOBBLE * core.util.Noise.fbm(seed + 0x5042L, x / BORDER_BLOB, z / BORDER_BLOB, 2);
        long gx = (long) Math.floor(wx / size), gz = (long) Math.floor(wz / size);
        long bestKey = 0;
        double best = Double.MAX_VALUE;
        for (long j = gz - 1; j <= gz + 1; j++)
            for (long i = gx - 1; i <= gx + 1; i++) {
                long h = core.util.Hash.of(seed, 0x5A4F4E45L, i, j);
                double px = (i + 0.15 + 0.7 * ((h >>> 11 & 0xFFFFF) / (double) 0x100000)) * size;
                double pz = (j + 0.15 + 0.7 * ((h >>> 31 & 0xFFFFF) / (double) 0x100000)) * size;
                double d = (wx - px) * (wx - px) + (wz - pz) * (wz - pz);
                if (d < best) { best = d; bestKey = h; }
            }
        return bestKey;
    }

    /** Zone borders bend by up to about this share of the zone size (zoneAt). */
    static final double ZONE_WARP = 0.3;
    static boolean exempt(Holder<Biome> b) {
        for (String t : EXEMPT_TAGS) if (b.is(tag(t))) return true;
        String n = name(b);
        for (String w : EXEMPT_WORDS) if (n.contains(w)) return true;
        return false;
    }

    static String categoryName(Holder<Biome> b) {
        String path = name(b);
        path = path.substring(path.indexOf(':') + 1);
        String cat = CATEGORIES[CATEGORIES.length - 1][0];
        outer:
        for (String[] c : CATEGORIES) {
            if (!c[1].isEmpty()) for (String t : c[1].split(" ")) if (b.is(tag(t))) { cat = c[0]; break outer; }
            if (!c[2].isEmpty()) for (String w : c[2].split(" ")) if (path.contains(w)) { cat = c[0]; break outer; }
        }
        return cat + climateClass(b);
    }

    /** The biome's own climate, from its temperature and rainfall (vanilla: taiga 0.25, plains 0.8, jungle 0.95 / 0.9, desert 2 / 0). */
    static String climateClass(Holder<Biome> b) {
        float t = b.value().getBaseTemperature();
        if (b.is(tag("c:is_snowy")) || b.is(tag("c:is_icy")) || t < 0.15f) return " (snowy)";
        if (t < 0.45f) return " (cool)";
        if (t < 0.9f) return "";
        return downfall(b) < 0.5f ? " (hot, dry)" : " (hot, wet)";
    }

    private static float downfall(Holder<Biome> b) {
        return b.value().climateSettings.downfall();
    }

    static final Map<String, TagKey<Biome>> TAGS = new ConcurrentHashMap<>();

    static TagKey<Biome> tag(String id) {
        return TAGS.computeIfAbsent(id, k -> TagKey.create(Registries.BIOME, Identifier.parse(k)));
    }

    static String name(Holder<Biome> b) {
        return b.unwrapKey().map(k -> k.identifier().toString()).orElse("?");
    }

}
