package dev.resonic.world;

import core.terrain.WorldModel;
import dev.resonic.mixin.ChunkGeneratorStructureStateAccessor;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

/**
 * Villages on flat ground (new worlds, WorldSettings.flatVillages; the user,
 * 2026-11-27: "if a village is going to be put on steep terrain, move it
 * elsewhere, even if it needs to be far").
 *
 * Vanilla gives every square of SPACING x SPACING chunks (34 for villages)
 * one candidate chunk, at a random offset 0 .. SPACING - SEPARATION (26) in
 * each axis; the village is built there if the biome allows. StructureMover
 * can only shift a village about 30 blocks (its start stays in that chunk),
 * which is how villages ended up pushed onto hills. Here the candidate chunk
 * ITSELF is chosen again (RandomSpreadPlacementMixin, isPlacementChunk):
 * if vanilla's chunk is steep, the nearest flat chunk with a village biome
 * anywhere in the same 26 x 26 chunk range is taken instead, up to about 400
 * blocks away. Same square, so vanilla's spacing between villages holds
 * and there are as many villages as before. The village is then generated
 * and stored there like any other.
 *
 * "Flat": the natural ground (WorldModel.naturalGroundY, before river
 * valleys; rivers are StructureMover's job) at 9 x 9 points 10 blocks apart
 * round the village's centre varies by at most FLAT_RANGE blocks, and all of
 * it is land. If no chunk in the range is flat, the flattest one with a
 * village biome is taken (better than the hill). A square whose own
 * candidate has no village biome is left alone: vanilla builds nothing
 * there, and moving it would add villages.
 *
 * Deterministic and order independent: the choice depends only on the seed,
 * the terrain model and the biome table, and is cached per square.
 *
 * Known: /locate and explorer maps ask getPotentialStructureChunk, which is
 * redirected too (the mixin) once the world has placed any structure; until
 * then they would point at vanilla's chunk.
 * Rejected: making StructureMover search farther (a start stored in one
 * chunk cannot reach pieces more than 8 chunks away), and searching outside
 * the square (two villages could then end up next to each other).
 */
public final class VillageSites {
    private VillageSites() {}

    /** Largest height range (blocks) of a flat village site. */
    static final double FLAT_RANGE = 10.0;
    /** Points sampled per axis round the centre, and their spacing (blocks). */
    static final int GRID = 9, STEP = 10;
    /** Candidate chunks tried every this many chunks (both axes). */
    static final int SEARCH_STEP = 2;

    private record Key(WorldModel model, int cellX, int cellZ, boolean mansion) {
        Key(WorldModel model, int cellX, int cellZ) { this(model, cellX, cellZ, false); }
    }
    private static final ConcurrentHashMap<Key, ChunkPos> SITES = new ConcurrentHashMap<>();
    /** Whether a placement is the villages set (by identity), and the last state seen with it (for /locate). */
    private static final ConcurrentHashMap<RandomSpreadStructurePlacement, Holder<StructureSet>> VILLAGE_SETS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<RandomSpreadStructurePlacement, Boolean> NOT_VILLAGES = new ConcurrentHashMap<>();
    /** The same for the woodland mansions set (see chooseDry). */
    private static final ConcurrentHashMap<RandomSpreadStructurePlacement, Holder<StructureSet>> MANSION_SETS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<RandomSpreadStructurePlacement, Boolean> NOT_MANSIONS = new ConcurrentHashMap<>();
    private static volatile ChunkGeneratorStructureState lastState;
    /** Guard: while we ask vanilla for its own chunk, the redirect is off. */
    private static final ThreadLocal<Boolean> VANILLA = ThreadLocal.withInitial(() -> false);

    /** Our chunk for the square holding chunk (x, z), or null to leave vanilla's (not villages, not Resonic, feature off). */
    public static ChunkPos site(RandomSpreadStructurePlacement p, ChunkGeneratorStructureState state, int x, int z) {
        if (VANILLA.get()) return null;
        if (state == null) state = lastState;
        if (state == null) return null;
        Holder<StructureSet> set = villageSet(p, state);
        boolean mansion = false;
        if (set == null) {
            set = namedSet(p, state, "minecraft:woodland_mansions", MANSION_SETS, NOT_MANSIONS);
            mansion = set != null;
        }
        if (set == null) return null;
        WorldModel model = ResonicChunkGenerator.modelOf(state.randomState());
        if (model == null || (!mansion && !model.settings.flatVillages)) return null;
        lastState = state;
        int spacing = p.spacing();
        int cx = Math.floorDiv(x, spacing), cz = Math.floorDiv(z, spacing);
        Key key = new Key(model, cx, cz, mansion);
        ChunkPos c = SITES.get(key);
        if (c != null) return c;
        if (SITES.size() > 20000) SITES.clear();
        final ChunkGeneratorStructureState st = state;
        c = mansion ? chooseDry(p, st, set, model, x, z, cx, cz) : choose(p, st, set, model, x, z, cx, cz, null);
        SITES.put(key, c);
        return c;
    }

    /**
     * Runs work with no village moved (vanilla's sites only), whatever state was
     * seen last: BorderStatsRun's vanilla samples ask placements without a
     * state, which would otherwise fall back to lastState, a Resonic world's.
     */
    public static <T> T vanillaSites(java.util.function.Supplier<T> work) {
        boolean was = VANILLA.get();
        VANILLA.set(true);
        try {
            return work.get();
        } finally {
            VANILLA.set(was);
        }
    }

    private static Holder<StructureSet> villageSet(RandomSpreadStructurePlacement p, ChunkGeneratorStructureState state) {
        return namedSet(p, state, "minecraft:villages", VILLAGE_SETS, NOT_VILLAGES);
    }

    private static Holder<StructureSet> namedSet(RandomSpreadStructurePlacement p, ChunkGeneratorStructureState state, String id,
                                                 ConcurrentHashMap<RandomSpreadStructurePlacement, Holder<StructureSet>> yes,
                                                 ConcurrentHashMap<RandomSpreadStructurePlacement, Boolean> no) {
        Holder<StructureSet> h = yes.get(p);
        if (h != null) return h;
        if (no.containsKey(p)) return null;
        for (Holder<StructureSet> s : state.possibleStructureSets()) {
            if (s.value().placement() == p && s.unwrapKey().map(k -> k.identifier().toString().equals(id)).orElse(false)) {
                yes.put(p, s);
                return s;
            }
        }
        no.put(p, true);
        return null;
    }

    /**
     * Woodland mansions off rivers and lakes (the user, 2026-12-07: seed
     * -1244477812907697794 at -3384 8059, "there is a mansion on a river").
     * A mansion is about 70 blocks across, too wide for StructureMover's
     * shift (a start may reach only 8 chunks from its stored chunk) to clear
     * a river, so it stayed on it. Instead, as for villages, the candidate
     * chunk itself is chosen again: if vanilla's has water within
     * MANSION_REACH of it, the nearest dry chunk of the same square (spacing
     * 80, so up to 60 x 60 chunks) in the mansion's biome is taken. A square
     * whose own candidate is not in that biome is left alone (no new
     * mansions), and one with no dry chunk keeps vanilla's.
     */
    private static ChunkPos chooseDry(RandomSpreadStructurePlacement p, ChunkGeneratorStructureState state, Holder<StructureSet> set,
                                      WorldModel model, int x, int z, int cx, int cz) {
        ChunkPos orig;
        VANILLA.set(true);
        try {
            orig = p.getPotentialStructureChunk(state.getLevelSeed(), x, z);
        } finally {
            VANILLA.set(false);
        }
        BiomeSource biomes = ((ChunkGeneratorStructureStateAccessor) state).resonic$biomeSource();
        if (villageBiome(model, state, biomes, set, orig) != NATIVE || dry(model, orig)) return orig;
        int span = p.spacing() - p.separation();
        List<int[]> cand = new ArrayList<>();
        for (int oz = 0; oz < span; oz += SEARCH_STEP) for (int ox = 0; ox < span; ox += SEARCH_STEP) {
            cand.add(new int[] {cx * p.spacing() + ox, cz * p.spacing() + oz});
        }
        cand.sort((a, b) -> Long.compare(d2(a, orig), d2(b, orig)));
        for (int[] a : cand) {
            ChunkPos c = new ChunkPos(a[0], a[1]);
            if (villageBiome(model, state, biomes, set, c) == NATIVE && dry(model, c)) {
                if (System.getProperty("resonic.selfcheck") != null) {
                    dev.resonic.Resonic.LOGGER.info("Resonic: mansion site {} {} was by water, moved to {} {}", midX(orig), midZ(orig), midX(c), midZ(c));
                }
                return c;
            }
        }
        return orig;
    }

    /** How far round a mansion's chunk (blocks, from its middle) no river, lake or sea may be. */
    static final int MANSION_REACH = 56, MANSION_STEP = 4;

    /** True if no river, lake or sea water lies within MANSION_REACH of the chunk's middle. */
    private static boolean dry(WorldModel model, ChunkPos c) {
        double sea = model.settings.seaLevel;
        for (int j = -MANSION_REACH; j <= MANSION_REACH; j += MANSION_STEP) for (int i = -MANSION_REACH; i <= MANSION_REACH; i += MANSION_STEP) {
            int bx = midX(c) + i, bz = midZ(c) + j;
            if (model.inlandWaterAt(bx, bz, 0.0) || model.naturalGroundY(bx + 0.5, bz + 0.5) < sea) return false;
        }
        return true;
    }

    private static ChunkPos choose(RandomSpreadStructurePlacement p, ChunkGeneratorStructureState state, Holder<StructureSet> set,
                                   WorldModel model, int x, int z, int cx, int cz, List<String> why) {
        ChunkPos orig;
        VANILLA.set(true);
        try {
            orig = p.getPotentialStructureChunk(state.getLevelSeed(), x, z);
        } finally {
            VANILLA.set(false);
        }
        BiomeSource biomes = ((ChunkGeneratorStructureStateAccessor) state).resonic$biomeSource();
        double r0 = range(model, orig);
        int kind0 = villageBiome(model, state, biomes, set, orig);
        if (why != null) {
            why.add(String.format(java.util.Locale.ROOT, "1. The world is split into village squares of %d x %d chunks; this is square %d %d. "
                + "Vanilla picks one random chunk in each (never in its last %d chunks of each side, so villages stay apart): chunk %d %d, block %d %d, in %s.",
                p.spacing(), p.spacing(), cx, cz, p.separation(), orig.x, orig.z, midX(orig), midZ(orig), biomeName(model, state, biomes, orig)));
            why.add(kind0 != NATIVE
                ? "2. That is not a village biome, so vanilla builds nothing in this square and Resonic leaves it so (moving it would add villages)."
                : String.format(java.util.Locale.ROOT, "2. Its ground over %d x %d blocks round the centre varies by %s blocks (flat means %.0f or less, and no sea).",
                    (GRID - 1) * STEP, (GRID - 1) * STEP, Double.isInfinite(r0) ? "infinitely (sea in it)" : String.valueOf(Math.round(r0)), FLAT_RANGE));
        }
        if (kind0 != NATIVE) return orig;   // vanilla builds nothing here: leave it
        if (r0 <= FLAT_RANGE) {                                              // flat already
            if (why != null) why.add("3. Flat enough: the village stays on vanilla's chunk.");
            return orig;
        }
        int span = p.spacing() - p.separation();
        List<int[]> cand = new ArrayList<>();
        for (int oz = 0; oz < span; oz += SEARCH_STEP) for (int ox = 0; ox < span; ox += SEARCH_STEP) {
            cand.add(new int[] {cx * p.spacing() + ox, cz * p.spacing() + oz});
        }
        cand.sort((a, b) -> Long.compare(d2(a, orig), d2(b, orig)));
        // The nearest flat site in a village's own biome; failing that the
        // nearest flat site in a kindred one (EXTRA: plains villages in
        // forests, taiga villages in old growth taiga, snowy villages in snowy
        // taiga; the user, 2026-11-27, "if need be"); failing both the
        // flattest site in its own biome, as before.
        ChunkPos best = orig, flatExtra = null;
        double bestR = r0;
        for (int[] a : cand) {
            ChunkPos c = new ChunkPos(a[0], a[1]);
            double r = range(model, c);
            if (r >= bestR && (flatExtra != null || r > FLAT_RANGE)) continue;
            int kind = villageBiome(model, state, biomes, set, c);
            if (kind == NATIVE && r < bestR) {
                best = c;
                bestR = r;
                if (r <= FLAT_RANGE) break;                                   // nearest flat site
            } else if (kind == EXTRA && r <= FLAT_RANGE && flatExtra == null) {
                flatExtra = c;
            }
        }
        boolean extra = false;
        if (bestR > FLAT_RANGE && flatExtra != null) {
            best = flatExtra;
            bestR = range(model, flatExtra);
            extra = true;
            if (why == null) EXTRA_SITES.add(new Key(model, best.x, best.z));
        }
        if (why != null) {
            String to = String.format(java.util.Locale.ROOT, "chunk %d %d, block %d %d (%d blocks away), in %s, ground varying by %d blocks",
                best.x, best.z, midX(best), midZ(best), Math.round(Math.hypot(midX(best) - midX(orig), midZ(best) - midZ(orig))),
                biomeName(model, state, biomes, best), Math.round(bestR));
            why.add(best.equals(orig) ? "3. Not flat, and no flatter chunk in this square has a village biome: the village stays on vanilla's chunk."
                : extra ? "3. Not flat, and no chunk of the square in the village's own biome is flat: moved to the nearest flat chunk in a kindred biome, " + to + "."
                : bestR <= FLAT_RANGE ? "3. Not flat: moved to the nearest flat chunk of the square in a village biome, " + to + "."
                : "3. Not flat, and nothing in the square is: moved to the flattest chunk in a village biome, " + to + ".");
        }
        if (System.getProperty("resonic.selfcheck") != null) {
            dev.resonic.Resonic.LOGGER.info("Resonic: village site {} {} (ground range {}) moved to {} {} (range {})",
                midX(orig), midZ(orig), Math.round(r0), midX(best), midZ(best), Math.round(bestR));
        }
        return best;
    }

    private static long d2(int[] a, ChunkPos o) {
        long dx = a[0] - o.x, dz = a[1] - o.z;
        return dx * dx + dz * dz;
    }

    /** Village centre of a chunk: jigsaw villages start at the chunk's low corner; +8 for its middle. */
    private static int midX(ChunkPos c) { return c.getMinBlockX() + 8; }
    private static int midZ(ChunkPos c) { return c.getMinBlockZ() + 8; }

    /** Height range of the natural ground round the chunk's village site; infinite if any of it is sea. */
    private static double range(WorldModel model, ChunkPos c) {
        if (iced(model, c)) return Double.POSITIVE_INFINITY;
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE, sea = model.settings.seaLevel;
        int half = GRID / 2;
        for (int j = -half; j <= half; j++) for (int i = -half; i <= half; i++) {
            double y = model.naturalGroundY(midX(c) + i * STEP + 0.5, midZ(c) + j * STEP + 0.5);
            if (y < sea) return Double.POSITIVE_INFINITY;
            lo = Math.min(lo, y);
            hi = Math.max(hi, y);
        }
        return hi - lo;
    }

    /**
     * No village on or beside a glacier (the user, 2026-12-12, seed 6 at 3506 -2399: a snowy village
     * inside an alpine valley, on its glacier): the ground under the ice is a valley's flat floor, so
     * the site looked flat. Any of today's ice within the site's grid and ICE_KEEP blocks round it
     * (sampled every ICE_STEP) counts as sea does: no site.
     */
    static final int ICE_KEEP = 24, ICE_STEP = 16;

    private static boolean iced(WorldModel model, ChunkPos c) {
        int reach = (GRID / 2) * STEP + ICE_KEEP;
        Object[] cache = new Object[1];
        for (int j = -reach; j <= reach; j += ICE_STEP) for (int i = -reach; i <= reach; i += ICE_STEP)
            if (core.terrain.GlacierIce.thicknessAt(model, midX(c) + i + 0.5, midZ(c) + j + 0.5, cache) > 0) return true;
        return false;
    }

    static final int NONE = 0, EXTRA = 1, NATIVE = 2;

    /**
     * NATIVE if a village of the set may stand in the surface biome at the
     * chunk's site (as Structure.isValidBiome asks), EXTRA if only in a
     * kindred biome (extraBiome), else NONE.
     */
    private static int villageBiome(WorldModel model, ChunkGeneratorStructureState state, BiomeSource biomes, Holder<StructureSet> set, ChunkPos c) {
        int bx = midX(c), bz = midZ(c);
        int by = (int) Math.floor(model.naturalGroundY(bx + 0.5, bz + 0.5));
        Holder<Biome> b = biomes.getNoiseBiome(QuartPos.fromBlock(bx), QuartPos.fromBlock(by), QuartPos.fromBlock(bz), state.randomState().sampler());
        int kind = NONE;
        for (StructureSet.StructureSelectionEntry e : set.value().structures()) {
            if (e.structure().value().biomes().contains(b)) return NATIVE;
            String village = e.structure().unwrapKey().map(k -> k.identifier().getPath()).orElse("");
            if (alsoNative(model, village, b)) return NATIVE;
            if (extraBiome(village, b)) kind = EXTRA;
        }
        return kind;
    }

    /**
     * Kindred biomes a village may be moved into when its own biome has no
     * flat site (the user, 2026-11-27: "putting plains villages in forests,
     * dark oak and birch forests if need be, similarly taiga villages into
     * old growth taiga and snowy villages into snowy taigas").
     */
    public static boolean extraBiome(String village, Holder<Biome> b) {
        String biome = b.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
        return switch (village) {
            case "village_plains" -> biome.equals("forest") || biome.equals("flower_forest") || biome.equals("birch_forest")
                || biome.equals("old_growth_birch_forest") || biome.equals("dark_forest");
            case "village_taiga" -> biome.equals("old_growth_pine_taiga") || biome.equals("old_growth_spruce_taiga");
            case "village_snowy" -> biome.equals("snowy_taiga");
            default -> false;
        };
    }

    /**
     * Biomes a village of a kind may stand in as freely as its own (not only when
     * its own has no flat site, as extraBiome): taiga villages in old-growth pine
     * and spruce taiga (WorldSettings.oldGrowthTaigaVillages; the user,
     * 2026-11-28: "let taiga villages spawn in old growths"). Vanilla's
     * village_taiga lists only the taiga.
     */
    public static boolean alsoNative(WorldModel model, String village, Holder<Biome> b) {
        if (model == null || !model.settings.oldGrowthTaigaVillages || !village.equals("village_taiga")) return false;
        String biome = b.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
        return biome.equals("old_growth_pine_taiga") || biome.equals("old_growth_spruce_taiga");
    }

    /** Sites in a kindred biome (choose): only there may a village stand in one (StructureMover). */
    private static final java.util.Set<Key> EXTRA_SITES = ConcurrentHashMap.newKeySet();

    /** True if chunk c of the world of `model` was chosen as a village site in a kindred biome. */
    public static boolean extraSite(WorldModel model, ChunkPos c) {
        return EXTRA_SITES.contains(new Key(model, c.x, c.z));
    }

    /**
     * As site, for a structure state that is not the world's own
     * (BorderStatsRun's other seeds): the state /locate falls back on
     * (lastState) stays the world's.
     */
    public static ChunkPos siteFor(RandomSpreadStructurePlacement p, ChunkGeneratorStructureState state, int x, int z) {
        ChunkGeneratorStructureState keep = lastState;
        try {
            return site(p, state, x, z);
        } finally {
            lastState = keep;
        }
    }

    /*
     * Fewer villages in Resonic worlds (the user, 2026-12-07: "why does resonic
     * have so many more villages than vanilla? it should be about the same
     * amount"; borderstats, 2600 x 2600 samples, had about 10.8 against
     * vanilla's 5.85: less ocean, wider taiga and snowy plains, taiga villages
     * in old-growth taiga). First a flat 55 % of the squares kept; then (the
     * user, the same day: "make villages more likely to spawn somewhere where
     * their town center has less cost ... if the cost is X, than it has
     * max(0,100-X) chance of appearing there") by the town centre's cost, as
     * the village's own growth counts it (VillageJigsaw.Cost): slope
     * (SLOPE_W x the average rise per block round the centre) plus water
     * (WATER_W, less the nearer water is, over WATER_CAP blocks). A village
     * on flat ground by a river nearly always stays; one on a dry hillside
     * rarely.
     */

    /** Blocks round the village site's middle whose slope counts (about a town centre and the streets leaving it). */
    static final int CENTRE_LOOK = 16;
    /** Distance step (blocks) of the water search round a village site. */
    static final int WATER_STEP = 4;

    private static final ConcurrentHashMap<Key, Double> KEEP = new ConcurrentHashMap<>();

    /** The town centre's cost at chunk c's village site, as VillageJigsaw.Cost counts it before any building. */
    static double centreCost(WorldModel model, ChunkPos c) {
        double[] gw = centre(model, c);
        return VillageJigsaw.SLOPE_W * gw[0] + VillageJigsaw.WATER_W * Math.min(VillageJigsaw.WATER_CAP, gw[1]) / VillageJigsaw.WATER_CAP;
    }

    /** The average rise per block round chunk c's village site, and the blocks to the nearest water (WATER_CAP: none near). */
    private static double[] centre(WorldModel model, ChunkPos c) {
        int mx = midX(c), mz = midZ(c);
        double[] acc = new double[2];
        VillageJigsaw.slope(model, new net.minecraft.world.level.levelgen.structure.BoundingBox(
            mx - CENTRE_LOOK, 0, mz - CENTRE_LOOK, mx + CENTRE_LOOK, 0, mz + CENTRE_LOOK), acc);
        double gradient = acc[1] == 0 ? 0 : acc[0] / acc[1];
        int water = VillageJigsaw.WATER_CAP;
        double sea = model.settings.seaLevel;
        search:
        for (int r = 0; r < VillageJigsaw.WATER_CAP; r += WATER_STEP) {
            int n = Math.max(1, (int) Math.ceil(2 * Math.PI * r / WATER_STEP));
            for (int k = 0; k < n; k++) {
                double a = 2 * Math.PI * k / n;
                int x = mx + (int) Math.round(r * Math.cos(a)), z = mz + (int) Math.round(r * Math.sin(a));
                if (model.inlandWaterAt(x, z, 0.0) || model.naturalGroundY(x + 0.5, z + 0.5) < sea) { water = r; break search; }
            }
        }
        return new double[] {gradient, water};
    }

    /** The roll a square's village must pass (under its keep chance) to be built; seed: the level's. */
    private static double keepRoll(long seed, int cx, int cz) {
        return core.util.Hash.unit(core.util.Hash.of(seed ^ 0x56494C4C41474553L, cx, cz));
    }

    private static String biomeName(WorldModel model, ChunkGeneratorStructureState state, BiomeSource biomes, ChunkPos c) {
        int bx = midX(c), bz = midZ(c), by = (int) Math.floor(model.naturalGroundY(bx + 0.5, bz + 0.5));
        return biomes.getNoiseBiome(QuartPos.fromBlock(bx), QuartPos.fromBlock(by), QuartPos.fromBlock(bz), state.randomState().sampler())
            .unwrapKey().map(k -> k.identifier().getPath().replace('_', ' ')).orElse("?");
    }

    /**
     * How the village square holding chunk `at` came to have its village where
     * it is, step by step, for /resonic villagesim (the user, 2026-12-07: "put
     * a first step showing how deciding to put the village there was
     * decided"): vanilla's random chunk, the move to flat ground (choose) and
     * the keep roll (thinned). Null if this is not a Resonic world with moved
     * villages.
     */
    public static List<String> explain(ChunkGeneratorStructureState state, ChunkPos at) {
        WorldModel model = ResonicChunkGenerator.modelOf(state.randomState());
        if (model == null || !model.settings.flatVillages) return null;
        RandomSpreadStructurePlacement p = null;
        Holder<StructureSet> set = null;
        for (Holder<StructureSet> s : state.possibleStructureSets()) {
            if (s.unwrapKey().map(k -> k.identifier().toString().equals("minecraft:villages")).orElse(false)
                && s.value().placement() instanceof RandomSpreadStructurePlacement rp) { p = rp; set = s; }
        }
        if (p == null) return null;
        int cx = Math.floorDiv(at.x, p.spacing()), cz = Math.floorDiv(at.z, p.spacing());
        List<String> why = new ArrayList<>();
        ChunkPos chosen = choose(p, state, set, model, at.x, at.z, cx, cz, why);
        if (!chosen.equals(at)) why.add("(This village's start is in chunk " + at.x + " " + at.z + ", not the chunk worked out here: it was most likely placed by an older build of Resonic.)");
        double[] gw = centre(model, chosen);
        double slope = VillageJigsaw.SLOPE_W * gw[0], water = VillageJigsaw.WATER_W * Math.min(VillageJigsaw.WATER_CAP, gw[1]) / VillageJigsaw.WATER_CAP;
        double keep = Math.max(0, 100 - slope - water), roll = keepRoll(state.getLevelSeed(), cx, cz) * 100;
        why.add(String.format(java.util.Locale.ROOT, "4. Town centre cost there: slope %.1f (rises %.2f per block within %d blocks) + water %.1f (%s) = %.1f. "
                + "Keep chance = 100 - cost = %.0f%%. This square's roll: %.0f, %s.",
            slope, gw[0], CENTRE_LOOK, water, gw[1] >= VillageJigsaw.WATER_CAP ? "no water within " + VillageJigsaw.WATER_CAP + " blocks" : "water " + Math.round(gw[1]) + " blocks away",
            slope + water, keep, roll, roll < keep ? "under it, so the village is built" : "not under it, so no village (yet this one stands: an older build placed it)"));
        return why;
    }

    /**
     * True if the village square holding chunk (x, z) is left empty: kept with
     * chance max(0, 100 - cost) % (see above), cost at the square's village
     * site (site). Asked through StructurePlacement's frequency test
     * (StructurePlacementMixin), which /locate and structure checks ask too, so
     * they agree with what is generated. Decided per square.
     */
    public static boolean thinned(StructurePlacement p, int x, int z, long seed) {
        if (VANILLA.get() || !(p instanceof RandomSpreadStructurePlacement rp)) return false;
        ChunkGeneratorStructureState st = lastState;
        if (st == null || villageSet(rp, st) == null) return false;
        WorldModel model = ResonicChunkGenerator.modelOf(st.randomState());
        if (model == null || !model.settings.flatVillages) return false;
        ChunkPos at = site(rp, st, x, z);
        if (at == null) return false;
        int cx = Math.floorDiv(x, rp.spacing()), cz = Math.floorDiv(z, rp.spacing());
        Key key = new Key(model, cx, cz);
        Double keep = KEEP.get(key);
        if (keep == null) {
            if (KEEP.size() > 20000) KEEP.clear();
            keep = Math.max(0, 100 - centreCost(model, at)) / 100.0;
            KEEP.put(key, keep);
        }
        return keepRoll(seed, cx, cz) >= keep;
    }

    /** Forgets the sites of one model (BorderStatsRun, done with another seed's model). */
    public static void forget(WorldModel model) {
        SITES.keySet().removeIf(k -> k.model() == model);
        EXTRA_SITES.removeIf(k -> k.model() == model);
        KEEP.keySet().removeIf(k -> k.model() == model);
    }

    public static void clear() {
        EXTRA_SITES.clear();
        KEEP.clear();
        SITES.clear();
        VILLAGE_SETS.clear();
        NOT_VILLAGES.clear();
        lastState = null;
    }
}
