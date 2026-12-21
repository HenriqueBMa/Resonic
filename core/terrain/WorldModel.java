package core.terrain;

import core.rivers.ColumnPatch;
import core.util.Noise;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The single entry point for the mod and the preview tool. One instance per
 * (seed, settings); thread-safe; every query is a pure function of its
 * arguments (caches only make it faster).
 */
public final class WorldModel {
    public final long seed;
    public final WorldSettings settings;

    private final RegionCache regions;
    /** Direct-mapped chunk cache: slot = hash(chunk) & mask. A collision just recomputes. */
    private final AtomicReferenceArray<ColumnPatch> chunks = new AtomicReferenceArray<>(CHUNK_SLOTS);
    private static final int CHUNK_SLOTS = 8192;

    /** @param settings must already be frozen ({@link WorldSettings#freeze()}) */
    public WorldModel(long seed, WorldSettings settings) {
        this.seed = seed;
        this.settings = settings;
        settings.shiftX = settings.shiftZ = 0;           // set here only: a second model of the same settings shifts alike
        if (settings.randomOrigin && settings.landType == WorldSettings.LAND_CONTINENTS) chooseOrigin();
        if (settings.centerX != 0 || settings.centerZ != 0) {
            double cell = settings.cellSize();           // whole nodes: the node grid stays where it was
            settings.shiftX += Math.round(settings.centerX / cell) * cell;
            settings.shiftZ += Math.round(settings.centerZ / cell) * cell;
        }        this.regions = new RegionCache(seed, settings, 6);
        this.lava = settings.plateContinents ? new LavaFlows(this) : null;
    }

    /** Lava of active volcanoes (plate worlds; null otherwise). */
    private final LavaFlows lava;
    /** Raw rasterized chunks (no coast guard, volcanic rock, lid or lava), for tracing lava over the ground. */
    private final AtomicReferenceArray<ColumnPatch> rawChunks = new AtomicReferenceArray<>(CHUNK_SLOTS);

    /** Chunk (cx, cz) as its region rasterizes it, before any later pass (see chunk). */
    ColumnPatch rawChunk(int cx, int cz) {
        int slot = (int) (core.util.Hash.of(0x524157, cx, cz) & (CHUNK_SLOTS - 1));
        ColumnPatch p = rawChunks.get(slot);
        if (p != null && p.x0 == cx << 4 && p.z0 == cz << 4) return p;
        Region r = regionAt((cx << 4) + 8, (cz << 4) + 8);
        p = r.rasterizer.rasterize(cx << 4, cz << 4, 16, 16);
        rawChunks.set(slot, p);
        return p;
    }

    /** rawChunk with the dunes and mesas laid on (shapedChunk). */
    private final AtomicReferenceArray<ColumnPatch> shapedChunks = new AtomicReferenceArray<>(CHUNK_SLOTS);

    /**
     * Chunk (cx, cz) as rawChunk, with the dunes and the mesas raised on it as chunk lays them: the ground
     * active lava flows over (LavaFlows), so a stream goes round a dune or over it instead of through it (the
     * user, 2026-12-20, seed -7921808147566231677 at -22 94 11662: "a lava flow cuts straight through a desert
     * dune"). Neither reads any other chunk.
     */
    ColumnPatch shapedChunk(int cx, int cz) {
        int slot = (int) (core.util.Hash.of(0x534850, cx, cz) & (CHUNK_SLOTS - 1));
        ColumnPatch p = shapedChunks.get(slot);
        if (p != null && p.x0 == cx << 4 && p.z0 == cz << 4) return p;
        Region r = regionAt((cx << 4) + 8, (cz << 4) + 8);
        p = r.rasterizer.rasterize(cx << 4, cz << 4, 16, 16);
        dunes(r, p);
        mesas(r, p);
        shapedChunks.set(slot, p);
        return p;
    }

    /** Continentalness a spot must have in region 0's plan to be chosen as the origin: inland of the coast by a little. */
    static final double ORIGIN_INLAND = 0.05;
    /** Tries at a random spot before falling back to the middle of the region. */
    static final int ORIGIN_TRIES = 4000;

    /**
     * Picks the world's origin (WorldSettings.randomOrigin): random nodes of
     * region 0 (by the seed) until one lies inland on its planned continent
     * (RegionLayout.continentalness at least ORIGIN_INLAND, as coarseLand
     * reads it) and not on a mushroom island; the grid of regions is then
     * shifted by that node's offset from the region's middle (whole nodes),
     * so it becomes world (0, 0). Only the plan is read: no region is built.
     * The plan depends only on the region's index, so the continent moves
     * whole; the finer terrain (noise in world coordinates) differs from the
     * unshifted world, as from any other seed. Rejected: translating every
     * world coordinate instead (the same terrain, just moved): every call
     * into the model, and every coordinate it hands back, would need the
     * offset (structures, maps, spawn, biome searches).
     */
    private void chooseOrigin() {
        int n = settings.regionCells;
        if (settings.plateContinents) { chooseOriginOnPlates(); return; }
        RegionLayout lay = layoutOf(0, 0);
        for (int t = 0; t < ORIGIN_TRIES; t++) {
            int i = (int) (core.util.Hash.unit(core.util.Hash.of(seed ^ 0x4F524947L, t, 1)) * n);
            int j = (int) (core.util.Hash.unit(core.util.Hash.of(seed ^ 0x4F524947L, t, 2)) * n);
            if (lay.continentalness(i + 0.5, j + 0.5) < ORIGIN_INLAND) continue;
            if (!Double.isNaN(lay.mushroomShape(i + 0.5, j + 0.5))) continue;
            settings.shiftX = (i - n / 2) * settings.cellSize();
            settings.shiftZ = (j - n / 2) * settings.cellSize();
            return;
        }
    }

    /**
     * Plate worlds: random nodes over the (2 ORIGIN_RINGS + 1)^2 regions round
     * region 0, the first that lies inland and not on a mushroom island; (0, 0) moves there. Every land node
     * is equally likely, so a landmass is chosen in proportion to its size (the
     * user, 2026-12-03: "im spawning too much on island chains"; until then the
     * search took region 0's land first, often only a few arc islands).
     * Falls back to the ring by ring search.
     */
    private void chooseOriginOnPlates() {
        int n = settings.regionCells, side = 2 * ORIGIN_RINGS + 1;
        java.util.Map<Long, RegionLayout> lays = new java.util.HashMap<>();
        for (int t = 0; t < ORIGIN_TRIES; t++) {
            long h = core.util.Hash.of(seed ^ 0x4F524947L, t, 7);
            int rx = (int) (core.util.Hash.unit(h) * side) - ORIGIN_RINGS, rz = (int) (core.util.Hash.unit(core.util.Hash.mix(h)) * side) - ORIGIN_RINGS;
            int i = (int) (core.util.Hash.unit(core.util.Hash.mix(h + 1)) * n), j = (int) (core.util.Hash.unit(core.util.Hash.mix(h + 2)) * n);
            RegionLayout lay = lays.computeIfAbsent(((long) rx << 32) ^ (rz & 0xffffffffL), k -> layoutOf(rx, rz));
            if (lay.continentalness(i + 0.5, j + 0.5) < ORIGIN_INLAND) continue;
            if (!Double.isNaN(lay.mushroomShape(i + 0.5, j + 0.5))) continue;   // not on a mushroom island (the user, 2026-12-07)
            settings.shiftX = ((long) rx * n + i - n / 2) * settings.cellSize();
            settings.shiftZ = ((long) rz * n + j - n / 2) * settings.cellSize();
            return;
        }
        for (int ring = 0; ring <= ORIGIN_RINGS; ring++) {
            for (int rz = -ring; rz <= ring; rz++) for (int rx = -ring; rx <= ring; rx++) {
                if (Math.max(Math.abs(rx), Math.abs(rz)) != ring) continue;
                RegionLayout lay = layoutOf(rx, rz);
                for (int t = 0; t < ORIGIN_TRIES; t++) {
                    int i = (int) (core.util.Hash.unit(core.util.Hash.of(seed ^ 0x4F524947L, t, 1, rx * 977L + rz)) * n);
                    int j = (int) (core.util.Hash.unit(core.util.Hash.of(seed ^ 0x4F524947L, t, 2, rx * 977L + rz)) * n);
                    if (lay.continentalness(i + 0.5, j + 0.5) < ORIGIN_INLAND) continue;
                    if (!Double.isNaN(lay.mushroomShape(i + 0.5, j + 0.5))) continue;
                    settings.shiftX = ((long) rx * n + i - n / 2) * settings.cellSize();
                    settings.shiftZ = ((long) rz * n + j - n / 2) * settings.cellSize();
                    return;
                }
            }
        }
    }

    static final int ORIGIN_RINGS = 6;

    /**
     * True if world (x, z) is on an active volcano (plate worlds): within
     * ACTIVE_CLEAR of its radius from an active edifice's centre (an active
     * cone of a field counts on its own). No village is built there
     * (dev.resonic.world.StructureMover).
     */
    public boolean onActiveVolcano(double x, double z) {
        if (!settings.plateContinents) return false;
        PlateWorld pw = PlateWorld.of(seed, settings);
        double cell = settings.cellSize();
        double gx = (x - Region.originOfX(0, settings)) / cell, gz = (z - Region.originOfZ(0, settings)) / cell;
        double e = LavaFlows.FLOW_MAX / cell;
        for (Volcanoes.Volcano v : pw.volcanoes.near(gx - e, gz - e, gx + e, gz + e)) {
            if (!v.active) continue;
            double reach = v.radius * ACTIVE_CLEAR + e;
            if (Math.hypot(gx - v.x, gz - v.z) < reach) return true;
        }
        return false;
    }

    /** Share of an active volcano's radius kept free of villages; its flows' length is added. */
    static final double ACTIVE_CLEAR = 1.1;

    /**
     * Temperature parameter active volcanoes' peaks and slopes are warmed to (vanilla's
     * band 0.2 .. 0.55: no snowy biome), and their ordinary land (just into the cool
     * band, -0.45 .. -0.15: no snowy biome there either). See climate.
     */
    static final double VOLCANO_WARM = 0.4, VOLCANO_WARM_LOW = -0.4;
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.List<Volcanoes.Volcano>> activeByRegion = new java.util.concurrent.ConcurrentHashMap<>();

    /** Volcano heat: full to HEAT_NEAR blocks past where lava comes out (crater and vents), none from HEAT_FAR (volcanoHeat). */
    static final double HEAT_NEAR = 64, HEAT_FAR = 160;
    /** How far (blocks) the heat's edge wanders, and the size of its bends (volcanoHeat). */
    static final double HEAT_WOBBLE = 15, HEAT_WOBBLE_SIZE = 40;

    /**
     * Whether (x, z) is on the upper cone of an active stratovolcano (within SUMMIT_RR of its radius): its
     * biome is stony peaks (climate). Warmed to the temperate band, a cone that the table took for slopes
     * got a plateau biome, forest (the user, 2026-12-15, seed -1822366106 at 397 191 -118: "the center of
     * this volcano is forest instead of stone peaks, which is kinda weird").
     */
    boolean activeSummit(double x, double z) {
        if (!settings.plateContinents) return false;
        double cell = settings.cellSize(), gx = (x - Region.originOfX(0, settings)) / cell, gz = (z - Region.originOfZ(0, settings)) / cell;
        for (Volcanoes.Volcano v : PlateWorld.of(seed, settings).volcanoes.near(gx - 1, gz - 1, gx + 1, gz + 1)) {
            if (!v.active || v.kind != Volcanoes.STRATO) continue;
            if (Math.abs(gx - v.x) > v.radius || Math.abs(gz - v.z) > v.radius) continue;
            if (v.rr(gx, gz) < SUMMIT_RR) return true;
        }
        return false;
    }

    /** Share of an active stratovolcano's radius that is stony peaks (activeSummit). */
    static final double SUMMIT_RR = 0.4;
    /** Erosion (vanilla's lowest bin) and weirdness (into its high slice) given to an active stratovolcano's summit. */
    static final double SUMMIT_EROSION = -0.8, SUMMIT_WEIRD = 0.45;

    /** How warm active volcanoes make (x, z), 0 .. 1: 1 near its lava's sources (HEAT_NEAR) and on the cone up to 0.8 of its radius, none from 1.15. */
    public double volcanoHeat(double x, double z) {
        if (!settings.plateContinents) return 0;
        int rx = Region.regionOfX(x, settings), rz = Region.regionOfZ(z, settings);
        double cell = settings.cellSize(), ox = Region.originOfX(0, settings), oz = Region.originOfZ(0, settings);
        java.util.List<Volcanoes.Volcano> list = activeByRegion.computeIfAbsent(((long) rx << 32) ^ (rz & 0xffffffffL), k -> {
            double gi0 = (Region.originOfX(rx, settings) - ox) / cell, gj0 = (Region.originOfZ(rz, settings) - oz) / cell, n = settings.regionSize() / cell;
            java.util.List<Volcanoes.Volcano> out = new java.util.ArrayList<>();
            for (Volcanoes.Volcano v : PlateWorld.of(seed, settings).volcanoes.near(gi0, gj0, gi0 + n, gj0 + n)) if (v.active) out.add(v);
            return out;
        });
        if (list.isEmpty()) return 0;
        double gx = (x - ox) / cell, gz = (z - oz) / cell, best = 0;
        for (Volcanoes.Volcano v : list) {
            double reach = v.reach();
            if (Math.abs(gx - v.x) > reach || Math.abs(gz - v.z) > reach) continue;
            // Only near where lava comes out, the crater and the flank vents (LavaFlows: within FLANK_RR_1 of
            // the radius, a cone of a field at its foot) (the user, 2026-12-15: "the warmth of a volcano must
            // come from their lava sources, shield volcanoes are warming ground that is too far away to have
            // any lava emerging from them"; a shield's heat reached about 1000 blocks out, its vents 450).
            double src = (v.kind == Volcanoes.CONE_FIELD ? LavaFlows.FLANK_CONE_RR : LavaFlows.FLANK_RR_1) * v.radius * cell;
            // Not a perfect ring: the edge wanders up to HEAT_WOBBLE blocks in or out (the user, 2026-12-15:
            // "make the temperature of the volcano not be as perfectly round, it can have 15 meters of variation").
            double d = Math.hypot(gx - v.x, gz - v.z) * cell + HEAT_WOBBLE * Noise.fbm(seed ^ 0x48454154L, x / HEAT_WOBBLE_SIZE, z / HEAT_WOBBLE_SIZE, 2);
            double near = 1 - Noise.smoothstep(src + HEAT_NEAR, src + HEAT_FAR, d);
            best = Math.max(best, Math.min(near, 1 - Noise.smoothstep(0.8, 1.15, v.rr(gx, gz))));
        }
        return best;
    }

    /**
     * Plate worlds: which of chunk (cx, cz)'s 256 columns (index z * 16 + x) lie
     * on an active volcano's edifice (not a caldera; out to its radius); null
     * where none do, and in other worlds.
     */
    public boolean[] activeVolcanoColumns(int cx, int cz) {
        if (!settings.plateContinents) return null;
        PlateWorld pw = PlateWorld.of(seed, settings);
        double cell = settings.cellSize(), ox = Region.originOfX(0, settings), oz = Region.originOfZ(0, settings);
        double gx0 = ((cx << 4) - ox) / cell, gz0 = ((cz << 4) - oz) / cell, gw = 16 / cell;
        java.util.List<Volcanoes.Volcano> act = new java.util.ArrayList<>();
        for (Volcanoes.Volcano v : pw.volcanoes.near(gx0 - 1, gz0 - 1, gx0 + gw + 1, gz0 + gw + 1)) {
            if (!v.active || v.kind == Volcanoes.CALDERA) continue;
            double r = v.reach();
            if (v.x + r < gx0 || v.x - r > gx0 + gw || v.z + r < gz0 || v.z - r > gz0 + gw) continue;
            act.add(v);
        }
        if (act.isEmpty()) return null;
        boolean[] out = new boolean[256];
        boolean any = false;
        for (int i = 0; i < 256; i++) {
            double gx = ((cx << 4) + (i & 15) + 0.5 - ox) / cell, gz = ((cz << 4) + (i >> 4) + 0.5 - oz) / cell;
            for (Volcanoes.Volcano v : act) if (v.rr(gx, gz) < 1.0) { out[i] = true; any = true; break; }
        }
        return any ? out : null;
    }

    /**
     * Plate worlds: which of chunk (cx, cz)'s 256 columns (index z * 16 + x) lie
     * on a volcano (any kind but impact craters, out to its radius) younger than
     * maxAge; null where none do, and in other worlds.
     */
    public boolean[] youngVolcanoColumns(int cx, int cz, double maxAge) {
        if (!settings.plateContinents) return null;
        PlateWorld pw = PlateWorld.of(seed, settings);
        double cell = settings.cellSize(), ox = Region.originOfX(0, settings), oz = Region.originOfZ(0, settings);
        double gx0 = ((cx << 4) - ox) / cell, gz0 = ((cz << 4) - oz) / cell, gw = 16 / cell;
        java.util.List<Volcanoes.Volcano> young = new java.util.ArrayList<>();
        for (Volcanoes.Volcano v : pw.volcanoes.near(gx0 - 1, gz0 - 1, gx0 + gw + 1, gz0 + gw + 1)) {
            if (v.kind == Volcanoes.IMPACT || v.age >= maxAge) continue;
            double r = v.reach();
            if (v.x + r < gx0 || v.x - r > gx0 + gw || v.z + r < gz0 || v.z - r > gz0 + gw) continue;
            young.add(v);
        }
        if (young.isEmpty()) return null;
        boolean[] out = new boolean[256];
        boolean any = false;
        for (int i = 0; i < 256; i++) {
            double gx = ((cx << 4) + (i & 15) + 0.5 - ox) / cell, gz = ((cz << 4) + (i >> 4) + 0.5 - oz) / cell;
            for (Volcanoes.Volcano v : young) if (v.rr(gx, gz) < 1.0) { out[i] = true; any = true; break; }
        }
        return any ? out : null;
    }

    /**
     * Plate worlds: impact craters whose ejecta reach chunk (cx, cz), each
     * {centre x, centre z (world blocks), rim radius (blocks), Volcanoes.METAL_ code,
     * age 0 .. 1, 1 if complex, depth (blocks under the level it struck)}. Empty in other worlds.
     */
    public java.util.List<double[]> impactsNear(int cx, int cz) {
        java.util.List<double[]> out = new java.util.ArrayList<>();
        if (!settings.plateContinents) return out;
        double cell = settings.cellSize(), ox = Region.originOfX(0, settings), oz = Region.originOfZ(0, settings);
        double gx0 = ((cx << 4) - ox) / cell, gz0 = ((cz << 4) - oz) / cell, gw = 16 / cell;
        for (Volcanoes.Volcano v : PlateWorld.of(seed, settings).volcanoes.near(gx0, gz0, gx0 + gw, gz0 + gw)) {
            if (v.kind != Volcanoes.IMPACT) continue;
            out.add(new double[] {ox + v.x * cell, oz + v.z * cell, v.radius * cell, v.metal, v.age, v.complex() ? 1 : 0, -v.sedimentTop() * settings.yScale});
        }
        return out;
    }

    /** Continentalness a caldera's floor counts as at least (climate). */
    static final double CALDERA_CONT = 0.25;
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.List<Volcanoes.Volcano>> calderasByRegion = new java.util.concurrent.ConcurrentHashMap<>();

    /** Plate worlds: whether (x, z) lies in a caldera's flattened floor (Volcanoes.Volcano.flatWeight > 0). */
    boolean calderaFloor(double x, double z) {
        if (!settings.plateContinents) return false;
        int rx = Region.regionOfX(x, settings), rz = Region.regionOfZ(z, settings);
        double cell = settings.cellSize(), ox = Region.originOfX(0, settings), oz = Region.originOfZ(0, settings);
        java.util.List<Volcanoes.Volcano> list = calderasByRegion.computeIfAbsent(((long) rx << 32) ^ (rz & 0xffffffffL), k -> {
            double gi0 = (Region.originOfX(rx, settings) - ox) / cell, gj0 = (Region.originOfZ(rz, settings) - oz) / cell, n = settings.regionSize() / cell;
            java.util.List<Volcanoes.Volcano> out = new java.util.ArrayList<>();
            for (Volcanoes.Volcano v : PlateWorld.of(seed, settings).volcanoes.near(gi0, gj0, gi0 + n, gj0 + n)) if (v.kind == Volcanoes.CALDERA) out.add(v);
            return out;
        });
        if (list.isEmpty()) return false;
        double gx = (x - ox) / cell, gz = (z - oz) / cell;
        for (Volcanoes.Volcano v : list) if (v.flatWeight(gx, gz) > 0) return true;
        return false;
    }

    /** A volcanic centre as /resonic volcanoes lists it: world block position, sizes in blocks. */
    public record VolcanoInfo(String kind, int x, int z, int height, int radius, int cones, boolean active, String age, int distance) {}

    /**
     * Plate worlds: the `count` volcanic centres nearest to world (x, z) within
     * maxBlocks (a cone field counts once, at its middle; its height is its
     * tallest cone). Empty in other worlds.
     */
    public java.util.List<VolcanoInfo> volcanoesNear(double x, double z, double maxBlocks, int count) {
        java.util.List<VolcanoInfo> out = new java.util.ArrayList<>();
        if (!settings.plateContinents) return out;
        PlateWorld pw = PlateWorld.of(seed, settings);
        double cell = settings.cellSize(), ox = Region.originOfX(0, settings), oz = Region.originOfZ(0, settings);
        double gx = (x - ox) / cell, gz = (z - oz) / cell, r = maxBlocks / cell;
        java.util.Map<Long, java.util.List<Volcanoes.Volcano>> centres = new java.util.LinkedHashMap<>();
        for (Volcanoes.Volcano v : pw.volcanoes.near(gx - r, gz - r, gx + r, gz + r)) if (v.kind != Volcanoes.IMPACT) centres.computeIfAbsent(v.centre, k -> new java.util.ArrayList<>()).add(v);   // impacts: impactCraters
        for (java.util.List<Volcanoes.Volcano> l : centres.values()) {
            double cx = 0, cz = 0, h = 0, rad = 0, age = 1;
            boolean active = false;
            for (Volcanoes.Volcano v : l) {
                cx += v.x / l.size(); cz += v.z / l.size();
                h = Math.max(h, v.height); rad = Math.max(rad, v.radius);
                active |= v.active; age = Math.min(age, v.age);
            }
            Volcanoes.Volcano v0 = l.get(0);
            if (v0.kind != Volcanoes.CONE_FIELD) { cx = v0.x; cz = v0.z; }
            double wx = ox + cx * cell, wz = oz + cz * cell, d = Math.hypot(wx - x, wz - z);
            if (d > maxBlocks) continue;
            String kind = switch (v0.kind) {
                case Volcanoes.STRATO -> "stratovolcano";
                case Volcanoes.SHIELD -> "shield volcano";
                case Volcanoes.CALDERA -> "caldera";
                default -> "cinder cone field";
            };
            // Active calderas erupt inside (a new cone on the floor, Volcanoes; "young" from
            // 2026-12-04, when they had no lava, until the user, 2026-12-19: "rename young
            // calderas to active calderas and let them have eruptions inside").
            String ageText = active ? "active" : age < 0.5 ? "dormant" : "extinct";
            out.add(new VolcanoInfo(kind, (int) Math.round(wx), (int) Math.round(wz), (int) Math.round(h * settings.yScale),
                (int) Math.round(rad * cell), v0.kind == Volcanoes.CONE_FIELD ? l.size() : 1, active, ageText, (int) Math.round(d)));
        }
        out.sort(java.util.Comparator.comparingInt(VolcanoInfo::distance));
        return out.size() > count ? new java.util.ArrayList<>(out.subList(0, count)) : out;
    }

    /** An impact crater as /resonic impacts lists it: meteorite, world block position, rim diameter and depth (blocks), age 0 .. 1. */
    public record ImpactInfo(String meteorite, int x, int z, int across, int depth, double age, int distance) {}

    /** Plate worlds: the count impact craters nearest to world (x, z) within maxBlocks. Empty in other worlds. */
    public java.util.List<ImpactInfo> impactCraters(double x, double z, double maxBlocks, int count) {
        java.util.List<ImpactInfo> out = new java.util.ArrayList<>();
        if (!settings.plateContinents) return out;
        PlateWorld pw = PlateWorld.of(seed, settings);
        double cell = settings.cellSize(), ox = Region.originOfX(0, settings), oz = Region.originOfZ(0, settings);
        double gx = (x - ox) / cell, gz = (z - oz) / cell, r = maxBlocks / cell;
        for (Volcanoes.Volcano v : pw.volcanoes.near(gx - r, gz - r, gx + r, gz + r)) {
            if (v.kind != Volcanoes.IMPACT) continue;
            double wx = ox + v.x * cell, wz = oz + v.z * cell, d = Math.hypot(wx - x, wz - z);
            if (d > maxBlocks) continue;
            out.add(new ImpactInfo(Volcanoes.METAL_NAMES[v.metal], (int) Math.round(wx), (int) Math.round(wz), (int) Math.round(2 * v.radius * cell),
                (int) Math.round(v.depthToday() * settings.yScale), v.age, (int) Math.round(d)));
        }
        out.sort(java.util.Comparator.comparingInt(ImpactInfo::distance));
        return out.size() > count ? new java.util.ArrayList<>(out.subList(0, count)) : out;
    }

    /** Keeps region (rx, rz) in memory, once made, until unpinRegion (each pin needs its own unpin). */
    public void pinRegion(int rx, int rz) {
        regions.pin(rx, rz);
    }

    public void unpinRegion(int rx, int rz) {
        regions.unpin(rx, rz);
    }

    public Region region(int rx, int rz) {
        return regions.get(rx, rz);
    }

    /** The region that owns world position (x, z). */
    public Region regionAt(double x, double z) {
        return regions.get(Region.regionOfX(x, settings), Region.regionOfZ(z, settings));
    }

    /**
     * Waterfalls (RiverRasterizer.falls: {x, z, dx, dz, water y, drop,
     * width}) landing in blocks [x0, x1) x [z0, z1), each from the region
     * that owns its landing spot.
     */
    public java.util.List<double[]> fallsNear(int x0, int z0, int x1, int z1) {
        java.util.List<double[]> out = new java.util.ArrayList<>();
        java.util.Set<Long> seen = new java.util.HashSet<>();
        double[][] pts = {{x0, z0}, {x1, z0}, {x0, z1}, {x1, z1}};
        for (double[] q : pts) {
            Region r = regionAt(q[0], q[1]);
            if (!seen.add(((long) r.rx << 32) ^ (r.rz & 0xFFFFFFFFL))) continue;
            for (double[] f : r.rasterizer.falls(x0, z0, x1 - x0, z1 - z0)) {
                Region o = regionAt(f[0], f[1]);
                if (o.rx == r.rx && o.rz == r.rz) out.add(f);
            }
        }
        return out;
    }

    /**
     * Cheap land test at world (x, z): the region's planned continents
     * (RegionLayout.continentalness above 0), without generating the region
     * (no erosion, no rivers, no coast shaping; a few blocks off at coasts).
     * Deterministic. For searches that look at far-away places only to tell
     * land from sea: vanilla's stronghold placement looks for a land biome
     * round each of 128 positions out to tens of thousands of blocks, and
     * every lookup through climate() generated the region there (about a
     * second and 60 MB each, 6 kept): on world load the regions kept pushing
     * each other out of the cache and were made again and again, several
     * minutes in all (the user, 2026-11-21: "it takes me several minutes to
     * generate a world"). See dev.resonic.world.ResonicBiomeSource.
     */
    public boolean coarseLand(double x, double z) {
        int rx = Region.regionOfX(x, settings), rz = Region.regionOfZ(z, settings);
        long key = ((long) rx << 32) ^ (rz & 0xffffffffL);
        RegionLayout lay = layouts.computeIfAbsent(key, k -> layoutOf(rx, rz));
        double cell = settings.cellSize();
        return lay.continentalness((x - Region.originOfX(rx, settings)) / cell, (z - Region.originOfZ(rz, settings)) / cell) > 0;
    }

    /**
     * Natural ground height (block y) at world (x, z): the terrain before
     * river valleys are cut, as the map draws it (TerrainSampler; the region
     * there is generated). Cheap per point once the region exists. For
     * dev.resonic.world.VillageSites, which looks for flat village sites.
     */
    public double naturalGroundY(double x, double z) {
        Region r = regionAt(x, z);
        double[] ts = new double[3];
        r.sampler.sample(x, z, ts);
        return settings.seaLevel - 1 + ts[core.rivers.TerrainSource.BASE] + ts[core.rivers.TerrainSource.DETAIL];
    }

    /** The plan of region (rx, rz): from the plates in plate worlds. */
    RegionLayout layoutOf(int rx, int rz) {
        return settings.plateContinents ? new RegionLayout(seed, rx, rz, settings.regionCells, PlateWorld.of(seed, settings))
            : new RegionLayout(seed, rx, rz, settings.regionCells, settings.landType, settings.landSizeBlocks / settings.cellSize(), settings.smallPlateaus);
    }

    /** Region layouts for coarseLand (small: a few dozen numbers each). */
    private final java.util.concurrent.ConcurrentHashMap<Long, RegionLayout> layouts = new java.util.concurrent.ConcurrentHashMap<>();

    // ------------------------------------------------------------------------
    // Columns
    // ------------------------------------------------------------------------

    /** Final columns of chunk (cx, cz): 16 x 16, index = (z & 15) * 16 + (x & 15). */
    public ColumnPatch chunk(int cx, int cz) {
        int slot = (int) (core.util.Hash.of(0x43484B, cx, cz) & (CHUNK_SLOTS - 1));
        ColumnPatch p = chunks.get(slot);
        if (p != null && p.x0 == cx << 4 && p.z0 == cz << 4) return p;
        // The region owning the chunk centre rasterizes the whole chunk. A chunk
        // can straddle a region border (when the region size is not a multiple
        // of 16); that is fine, because next to a border every region computes
        // the same deep sea (see Region "virtual nodes").
        Region r = regionAt((cx << 4) + 8, (cz << 4) + 8);
        p = r.rasterizer.rasterize(cx << 4, cz << 4, 16, 16);
        if (p.heads != null) roundHeads(p);                        // rounded valley heads below waterfalls
        dunes(r, p);                                               // sand dunes in hot lowlands (deserts)
        mesas(r, p);                                               // badlands stepped into flat tops and cliffs
        if (settings.glaciers) GlacierIce.apply(this, p);           // today's glaciers: their ice, and moraines where they end
        if (r.coast != null) r.coast.guard(p);                    // no caves through beaches (Coast.guard)
        if (r.volcanoes != null) r.volcanoes.surface(p, r);        // volcanic rock on the surface (plate worlds)
        if (settings.smallCaveMouths) CaveMouths.lid(seed, p);     // caves open the surface only through small mouths
        if (settings.plateContinents) OceanRifts.carve(this, p);    // the rift down mid-ocean ridges, magma on its floor
        if (lava != null) lava.apply(p);                           // lava lakes and flows of active volcanoes (plate worlds)
        chunks.set(slot, p);
        return p;
    }

/**
     * The ground below waterfalls easing into the land round it (ColumnPatch.
     * heads, RiverRasterizer step 5c'). A column there goes back up towards the
     * rasterized ground of its mirror column behind the fall's lip, by its
     * weight, never over its cap (blended). And where the valley's side wall
     * meets the wall at the fall in a sharp corner (the user, 2026-12-10: "one
     * can still pretty clearly see a sharp angle when the valley walls become
     * waterfall walls, the shape SHOULD be rounder like an U, although not
     * always ... u will have to occupy some of the corner water blocks with
     * terrain"), the corner is filled round: both walls nearer than the
     * column's radius (looking back up the stream and sideways away from it,
     * for dry ground at least at the column's water level, as blended), and
     * the column outside the circle of that radius touching both, it becomes
     * land, its height running from the one wall's to the other's.
     * Everything is read from the rasterizer's own output (rawChunk), so every
     * chunk agrees whatever the order. A column raised to its still water's
     * level or over it becomes dry ground (the water there is the lower water
     * round it, which stands no higher); below it, only its bed rises.
     */
    /**
     * How far from the very point where the two walls meet the corner gets
     * extra height (the user, 2026-12-10: "u only needed to add a few more
     * blocks to the very corner of the transtion, not everywhere else";
     * raising and widening the whole corner made thin, tall sheets of wall).
     */
    static final double CORNER_TIP = 6.0;

    private void roundHeads(ColumnPatch p) {
        java.util.HashMap<Long, Integer> seen = new java.util.HashMap<>();
        int[] nb = new int[9];
        for (int i = 0; i < p.heads.length; i++) {
            if (p.heads[i] == null) continue;
            int x = p.x0 + (i & 15), z = p.z0 + (i >> 4);
            int g = p.groundY[i];
            // The median of the 3 x 3 round it (the user, 2026-12-10: "smoove the
            // terrain you've just made, im seeing weird pillars and oddities
            // everywhere"): each column picks its height on its own, from the land
            // behind the lip and the walls it finds, so one can stand blocks over
            // its neighbours, or alone out of the water.
            int n = 0;
            for (int dz = -1; dz <= 1; dz++)
                for (int dx = -1; dx <= 1; dx++) nb[n++] = liftedCached(x + dx, z + dz, seen);
            java.util.Arrays.sort(nb);
            int ng = nb[4];
            if (ng <= g) continue;
            if (p.hasWater(i)) {
                // Falling water (over its pool) is the fall itself, holding the water above at the
                // lip: only its bed rises (dried, it left the lake above standing beside air, the
                // user, 2026-12-12, seed 0 at 6348 98 -1624).
                if (ng >= p.poolY[i] && p.waterY[i] > p.poolY[i]) ng = p.poolY[i] - 1;
                if (ng >= p.poolY[i]) {
                    p.waterY[i] = ColumnPatch.NO_WATER;
                    p.poolY[i] = ColumnPatch.NO_WATER;
                    p.flow[i] = 0;
                    p.flags[i] &= (byte) ~(ColumnPatch.RIVER | ColumnPatch.LAKE);
                } else if (ng > p.poolY[i] - 1) ng = p.poolY[i] - 1;
                if (ng <= g) continue;
            }
            p.groundY[i] = (short) ng;
        }
    }

    private int liftedCached(int x, int z, java.util.HashMap<Long, Integer> seen) {
        return seen.computeIfAbsent(((long) x << 32) ^ (z & 0xffffffffL), key -> lifted(x, z));
    }

    /**
     * Ground of world column (x, z) raised as roundHeads would on its own,
     * before the median (from the rasterizer's output only); a column with no
     * head keeps its ground.
     */
    private int lifted(int x, int z) {
        ColumnPatch q = rawChunk(x >> 4, z >> 4);
        int k = ((z & 15) << 4) | (x & 15), g = q.groundY[k];
        float[] h = q.heads == null ? null : q.heads[k];
        if (h == null) return g;
        int[] hit = new int[1];
        int ng = blended(x, z);
        float r = h[7];
        int wet = q.hasWater(k) ? q.poolY[k] : g + 1;
        double backD = wallAt(x, z, -h[8], -h[9], r, wet, hit), hb = hit[0];
        double sideD = backD < r ? wallAt(x, z, h[4], h[5], r, wet, hit) : r, hs = hit[0];
        if (backD < r && sideD < r) {
            double a = r - backD, b = r - sideD;
            if (a * a + b * b > (double) r * r) {
                // Right where the walls meet, the high end goes up towards
                // the cliff top at the lip beside it, less and less out to
                // CORNER_TIP blocks.
                double tip = 1.0 - (backD + sideD) / CORNER_TIP;
                if (tip > 0) {
                    int lx = (int) Math.floor(x + 0.5 - h[8] * h[6]), lz = (int) Math.floor(z + 0.5 - h[9] * h[6]);
                    double top = Math.min(h[3], rawChunk(lx >> 4, lz >> 4).groundY[((lz & 15) << 4) | (lx & 15)]);
                    if (top > hb) hb += (top - hb) * tip;
                }
                double tw = sideD / (backD + sideD);
                ng = Math.max(ng, (int) Math.floor(Math.min(h[3], hs + (hb - hs) * tw) + 0.5));
            }
        }
        return ng;
    }
    /** Ground of world column (x, z) as the rasterizer left it, raised towards its head's mirror (roundHeads), corners not filled. */
    private int blended(int x, int z) {
        ColumnPatch q = rawChunk(x >> 4, z >> 4);
        int k = ((z & 15) << 4) | (x & 15), g = q.groundY[k];
        float[] h = q.heads == null ? null : q.heads[k];
        if (h == null) return g;
        int mx = (int) Math.floor(h[0]), mz = (int) Math.floor(h[1]);
        double target = Math.min(h[3], rawChunk(mx >> 4, mz >> 4).groundY[((mz & 15) << 4) | (mx & 15)]);
        return target > g ? (int) Math.floor(g + (target - g) * h[2] + 0.5) : g;
    }

    /**
     * Blocks from world column (x, z) to the first column in direction (dx, dz)
     * whose ground (blended) is dry and at least `wet` (its ground in hit[0]),
     * looking up to r blocks; r if there is none.
     */
    private double wallAt(int x, int z, double dx, double dz, double r, int wet, int[] hit) {
        for (int d = 1; d <= (int) Math.ceil(r); d++) {
            int sx = (int) Math.floor(x + 0.5 + dx * d), sz = (int) Math.floor(z + 0.5 + dz * d);
            ColumnPatch q = rawChunk(sx >> 4, sz >> 4);
            int k = ((sz & 15) << 4) | (sx & 15), g = blended(sx, sz);
            if (g < wet || (q.hasWater(k) && g < q.poolY[k])) continue;
            hit[0] = g;
            return d - 0.5;
        }
        return r;
    }

/**
     * Sand dunes in deserts (the user, 2026-12-06: "can u add dunes to deserts?
     * right now they are too flat"): rows of transverse dunes across the wind,
     * about DUNE_LEN blocks apart, each a long gentle windward
     * slope and a steep slip face, DUNE_H_MIN .. DUNE_H_MAX tall (big dune seas
     * in some patches, low ripples in others), the crests wavy and broken into
     * pieces. Raised on the ground itself (ColumnPatch.groundY), so the surface
     * (sand over sandstone), structures and villages all stand on them. Only
     * where the climate makes desert (climate's values in vanilla's desert
     * cell, every DUNE_GRID blocks, smoothed over about 16 blocks) and in the hot
     * band (hotFrom), faded in over DUNE_HOT_FADE of temperature; not hills (relief fading out by DUNE_RELIEF) (badlands are left out by the table) below DUNE_ELEV; none within DUNE_WATER of
     * rivers and lakes, nor within DUNE_SHORE blocks over the sea, nor on
     * delta land.
     */
    private void dunes(Region r, ColumnPatch p) {
        if (r.temp == null) return;
        double ys = settings.yScale;
        double hot = hotFrom();
        // Cheap test first: the chunk's centre well outside the hot band has none.
        double cu = r.toU(p.x0 + 8.5), cv = r.toV(p.z0 + 8.5);
        double cBase = r.smoothHeight(cu, cv);
        if (r.temperature(cu, cv) - altitudeCooling(Math.max(0, cBase) / ys) < hot - 0.1) return;
        // Desert as the game picks it (vanilla's table: hottest temperature band, erosion bin 4, land, not the river
        // valley slice; a big river's cooled banks are savanna), every DUNE_GRID blocks round the chunk, smoothed.
        int G = DUNE_GRID, gn = 16 / G + 5;
        double[] des = new double[gn * gn];
        boolean any = false;
        for (int j = 0; j < gn; j++) for (int i = 0; i < gn; i++) {
            ClimateSample c = climate(p.x0 + (i - 2) * G, p.z0 + (j - 2) * G);
            boolean d = hotKind(c) == 1;
            des[j * gn + i] = d ? 1 : 0;
            any |= d;
        }
        if (!any) return;
        double[] sm = new double[gn * gn];
        for (int j = 0; j < gn; j++) for (int i = 0; i < gn; i++) {
            double s = 0; int c = 0;
            for (int dj = -2; dj <= 2; dj++) for (int di = -2; di <= 2; di++) {
                int ii = i + di, jj = j + dj;
                if (ii < 0 || jj < 0 || ii >= gn || jj >= gn) continue;
                s += des[jj * gn + ii]; c++;
            }
            sm[j * gn + i] = s / c;
        }
        int sea = settings.seaLevel;
        for (int k = 0; k < p.w * p.h; k++) {
            if (p.hasWater(k) || (p.flags[k] & (ColumnPatch.OCEAN | ColumnPatch.LAKE | ColumnPatch.RIVER | ColumnPatch.POND)) != 0) continue;
            int g = p.groundY[k];
            double wx = p.x0 + (k % p.w) + 0.5, wz = p.z0 + (k / p.w) + 0.5;
            double u = r.toU(wx), v = r.toV(wz);
            double base = r.smoothHeight(u, v), elev = base / ys;
            double m = r.temperature(u, v) - altitudeCooling(Math.max(0, elev)) - hot;
            double fx = (k % p.w) / (double) G + 2, fz = (k / p.w) / (double) G + 2;
            int ix = (int) fx, iz = (int) fz; double tx = fx - ix, tz = fz - iz;
            double dsr = (sm[iz * gn + ix] * (1 - tx) + sm[iz * gn + ix + 1] * tx) * (1 - tz) + (sm[(iz + 1) * gn + ix] * (1 - tx) + sm[(iz + 1) * gn + ix + 1] * tx) * tz;
            double w = Noise.smoothstep(0, DUNE_HOT_FADE, m) * Noise.smoothstep(0.35, 0.85, dsr);
            if (w <= 0) continue;
            double relief = r.bilinear(r.relief, u, v, 0f) / ys;
            w *= 1 - Noise.smoothstep(DUNE_RELIEF * 0.6, DUNE_RELIEF, relief);                  // hills
            w *= 1 - Noise.smoothstep(DUNE_ELEV - 10, DUNE_ELEV, elev);
            // Fades on smooth values only: one on the block height g - sea stepped the dune 3 to 4 blocks at each block of the ground under it (the user, 2026-12-06: "a dune which jumps several meters in a single block").
            w *= Noise.smoothstep(DUNE_WATER * 0.2, DUNE_WATER, p.waterDist[k] & 0xFF);
            w *= Noise.smoothstep(1, DUNE_SHORE, elev);
            if (w <= 0.02) continue;
            if (r.deltaZoneAt(u, v, wx, wz) != 0) continue;
            p.groundY[k] = (short) (g + Math.round(w * duneHeight(wx, wz)));
        }
    }

    /**
     * The dune field's height at (x, z), blocks, before the fades (dunes). One wind direction per
     * world, rows DUNE_LEN apart; their bending and the change of spacing (about +-30 %) come from
     * noise added to the phase, never from a direction or spacing multiplied by the position:
     * that (until 2026-12-06) packed the rows ever closer away from the world's middle, about
     * 10 blocks apart where the user looked ("I am seeing dunes 10 blocks apart").
     */
    double duneHeight(double x, double z) {
        double ang = 2 * Math.PI * core.util.Hash.unit(core.util.Hash.of(seed, 0x44554E45L, 1L));
        double along = x * Math.cos(ang) + z * Math.sin(ang), across = -x * Math.sin(ang) + z * Math.cos(ang);
        double phase = along / DUNE_LEN
            + 3.0 * Noise.simplex(seed + 0x44554E46L, x / 1500.0, z / 1500.0)          // rows swing round slowly, spacing varies
            + 1.0 * Noise.simplex(seed + 0x44554E47L, across / 700.0, along / 1800.0)   // wavy crests (sizes doubled with DUNE_LEN, 2026-12-07)
            + 0.15 * Noise.simplex(seed + 0x44554E48L, x / 120.0, z / 120.0);
        double f = phase - Math.floor(phase);
        double prof = f < DUNE_STOSS ? Noise.smoothstep(0, 1, f / DUNE_STOSS) : 1 - Noise.smoothstep(0, 1, (f - DUNE_STOSS) / (1 - DUNE_STOSS));
        // Crests broken into pieces, and big dune seas in some patches, low dunes in others.
        double piece = Noise.smoothstep(-0.45, 0.35, Noise.simplex(seed + 0x44554E49L, across / 400.0, along / 1000.0));
        double sea = 0.5 + 0.5 * Noise.simplex(seed + 0x44554E4AL, x / 2500.0, z / 2500.0);
        double hgt = DUNE_H_MIN + (DUNE_H_MAX - DUNE_H_MIN) * sea;
        return hgt * prof * (0.5 + 0.5 * piece);
    }

    /**
     * Badlands stepped into mesas (the user, 2026-12-07: "badlands and wooded
     * badlands barely show their colors, they are smooth without the plateau
     * shape that is expected of them"). The clay bands show on steep faces
     * (on a gentle slope the top block is mostly plain terracotta), and
     * Resonic's badlands were smooth hills. Here the ground is stepped
     * (mesaHeight): level tops, sheer cliffs between them. Only raised, never
     * lowered (no column drops beside river or lake water), and not near
     * water or at the badlands' edge, where a cliff ends the steps. Only where the game picks
     * badlands (vanilla's table: the hottest band, erosion bins 0-3, inland,
     * not the river valley slice), tested every DUNE_GRID blocks and smoothed.
     */
    private void mesas(Region r, ColumnPatch p) {
        if (r.temp == null || !settings.plateContinents) return;
        double ys = settings.yScale;
        double cu = r.toU(p.x0 + 8.5), cv = r.toV(p.z0 + 8.5);
        double cBase = r.smoothHeight(cu, cv);
        if (r.temperature(cu, cv) - altitudeCooling(Math.max(0, cBase) / ys) < hotFrom() - 0.1) return;
        // The badlands test every G blocks out to MESA_REACH round the chunk (MESA_REACH: how far the edge
        // can be and still hold a column's height down, the highest step over MESA_SLOPE), smoothed.
        int G = DUNE_GRID, gm = MESA_REACH / G + 1, gn = 16 / G + 2 * gm + 1;
        double[] bad = new double[gn * gn];
        boolean any = false;
        for (int j = 0; j < gn; j++) for (int i = 0; i < gn; i++) {
            ClimateSample c = climate(p.x0 + (i - gm) * G, p.z0 + (j - gm) * G);
            boolean b = hotKind(c) == 2;
            bad[j * gn + i] = b ? 1 : 0;
            any |= b;
        }
        if (!any) return;
        double[] sm = new double[gn * gn];
        for (int j = 0; j < gn; j++) for (int i = 0; i < gn; i++) {
            double s = 0; int c = 0;
            for (int dj = -2; dj <= 2; dj++) for (int di = -2; di <= 2; di++) {
                int ii = i + di, jj = j + dj;
                if (ii < 0 || jj < 0 || ii >= gn || jj >= gn) continue;
                s += bad[jj * gn + ii]; c++;
            }
            sm[j * gn + i] = s / c;
        }
        // Inside the badlands (the smoothed share past MESA_EDGE), every block out to MESA_REACH round the
        // chunk, and the blocks outside it there, for each column's distance to the edge.
        int M = MESA_REACH, FW = 16 + 2 * M;
        java.util.List<int[]> outside = new java.util.ArrayList<>();
        boolean[] inside = new boolean[FW * FW];
        for (int j = 0; j < FW; j++) for (int i = 0; i < FW; i++) {
            double fx = (i - M) / (double) G + gm, fz = (j - M) / (double) G + gm;
            int ix = Math.min(gn - 2, (int) fx), iz = Math.min(gn - 2, (int) fz); double tx = fx - ix, tz = fz - iz;
            double bs = (sm[iz * gn + ix] * (1 - tx) + sm[iz * gn + ix + 1] * tx) * (1 - tz) + (sm[(iz + 1) * gn + ix] * (1 - tx) + sm[(iz + 1) * gn + ix + 1] * tx) * tz;
            inside[j * FW + i] = bs >= MESA_EDGE;
            if (!inside[j * FW + i]) outside.add(new int[] {i - M, j - M});
        }
        for (int k = 0; k < p.w * p.h; k++) {
            if (p.hasWater(k) || (p.flags[k] & (ColumnPatch.OCEAN | ColumnPatch.LAKE | ColumnPatch.RIVER | ColumnPatch.POND)) != 0) continue;
            int lx = k % p.w, lz = k / p.w;
            if (!inside[(lz + M) * FW + lx + M]) continue;
            int g = p.groundY[k];
            double wx = p.x0 + lx + 0.5, wz = p.z0 + lz + 0.5;
            // No partly raised tops at the edges, by water or at the badlands' edge (a top half raised
            // tilted down to them; the user, 2026-12-07: "it would be better if they werent sloped on one
            // side unless absolutely necessary"): the full mesa, but no higher than MESA_SLOPE blocks
            // per block of distance from the edge, so it ends in a steep slope like a step's. The edge:
            // MESA_WATER_FROM blocks from water, and the badlands' own edge.
            int d2 = Integer.MAX_VALUE;
            for (int[] o : outside) d2 = Math.min(d2, (o[0] - lx) * (o[0] - lx) + (o[1] - lz) * (o[1] - lz));
            double dEdge = d2 == Integer.MAX_VALUE ? 1e9 : Math.sqrt(d2) - 0.5;
            double dist = Math.min(dEdge, (p.waterDist[k] & 0xFF) - MESA_WATER_FROM);
            if (dist <= 0) continue;
            double t = mesaOnVolcanoes(r, wx, wz, g);
            t = Math.min(t, g + MESA_SLOPE * dist);
            if (t <= g) continue;
            p.groundY[k] = (short) Math.round(t);
            p.mesa[k] = true;
        }
    }

    /**
     * The stepped ground at (x, z) over ground g (blocks) with the volcanoes
     * there (mesas): the mesas are laid on the ground without the cones, and a
     * cone is put back as everywhere else (Volcanoes.raise): an old one's height
     * added on top of the mesas, a young one standing at its own height, the
     * higher of it and the mesas; between, by age (the user, 2026-12-19: "mesa
     * plateaus shouldn't be placed on top of active volcanoes, it should be the
     * same rule as elsewhere: max height between the 2 if the volcano is young,
     * summed height if it is old"). Until then the steps' flat tops were cut
     * into the cones themselves.
     */
    double mesaOnVolcanoes(Region r, double x, double z, double g) {
        double[] lf = new double[2];
        volcanoLift(r, x, z, lf);
        if (lf[0] < 0.5) return mesaHeight(x, z, g, hillSlope(r, x, z));
        // Old: from age MESA_OLD0 (dormant) to MESA_OLD1; active ones (age <= 0.05) wholly young, as a
        // trace of the mesas' height on their cones drew 1-2 block chunk-sized steps.
        double add = lf[0], age = Noise.smoothstep(MESA_OLD0, MESA_OLD1, lf[1]), g0 = g - add;
        // The hill under the mesas: the smooth ground's slope without the cone.
        double[] q = new double[2];
        double hx = 0, hz = 0;
        for (int s = -1; s <= 1; s += 2) {
            volcanoLift(r, x + 3 * s, z, q);
            hx += s * (r.smoothHeight(r.toU(x + 3 * s), r.toV(z)) - q[0]);
            volcanoLift(r, x, z + 3 * s, q);
            hz += s * (r.smoothHeight(r.toU(x), r.toV(z + 3 * s)) - q[0]);
        }
        double lift = mesaHeight(x, z, g0, Math.hypot(hx, hz) / 6) - g0;
        return g + age * lift + (1 - age) * Math.max(0, lift - add);
    }

    /** Volcano ages (Volcanoes: active up to 0.05, dormant 0.15 .. 0.5, extinct past) over which mesas go from round a cone (young) to on it (old). */
    static final double MESA_OLD0 = 0.15, MESA_OLD1 = 0.6;

    /** Volcanoes.Field.lift at world (x, z) of region r: {blocks the cones add, the highest one's age}; {0, 1} without volcanoes. */
    private static void volcanoLift(Region r, double x, double z, double[] out) {
        out[0] = 0; out[1] = 1;
        if (r.volcanoes == null) return;
        r.volcanoes.lift(r.volcanoes.gi0 + r.toU(x) + 0.5, r.volcanoes.gj0 + r.toV(z) + 0.5, out);
    }

    /** The slope (blocks per block) of the region's smooth ground at (x, z), over 3 blocks each way (mesas: how fast the hill under a step climbs). */
    private static double hillSlope(Region r, double x, double z) {
        double dx = r.smoothHeight(r.toU(x + 3), r.toV(z)) - r.smoothHeight(r.toU(x - 3), r.toV(z));
        double dz = r.smoothHeight(r.toU(x), r.toV(z + 3)) - r.smoothHeight(r.toU(x), r.toV(z - 3));
        return Math.hypot(dx, dz) / 6;
    }

    /**
     * The stepped ground over ground g, blocks; never under g (mesas): the next
     * mesa level up, less MESA_KEEP of the way back to g. The levels are the
     * same everywhere in a world, MESA_STEP_MIN .. MESA_STEP_MAX apart (picked
     * per step), as rock layers lie level: a top is flat whichever way the hill
     * under it ran, and each step up is a sheer cliff. (Until 2026-12-07 the
     * step and the levels varied with position, which tilted the tops by up to
     * a block in three, and a riser took MESA_RISER of the way, a slope on
     * gentle hills; the user: "im still seing slopes that are light, 30º".)
     * So that low badlands are not one flat sheet, the levels are shifted, by
     * up to a step, in patches about MESA_PATCH blocks across (warped cells):
     * neighbouring tables stand at different heights, a cliff between them.
     */
    double mesaHeight(double x, double z, double g, double hill) {
        double warp = 0.35 * Noise.simplex(seed + 0x4D455342L, x / 150.0, z / 150.0);
        // The patches' borders wander at small scale too (notches and spurs in the walls along them).
        double jx = MESA_EDGE_JAG * Noise.fbm(seed + 0x4D455346L, x / 14.0, z / 14.0, 2), jz = MESA_EDGE_JAG * Noise.fbm(seed + 0x4D455347L, x / 14.0, z / 14.0, 2);
        double px = (x + jx) / MESA_PATCH + warp, pz = (z + jz) / MESA_PATCH - warp;
        // The two nearest patch centres (jittered grid), and how far the column is from the border between them.
        int bx = (int) Math.floor(px), bz = (int) Math.floor(pz);
        double d1 = Double.MAX_VALUE, d2 = Double.MAX_VALUE, ax = 0, az = 0, cx2 = 0, cz2 = 0;
        long c1 = 0, c2 = 0;
        for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {
            long h = core.util.Hash.of(seed + 0x4D455343L, bx + i, bz + j);
            double fx = bx + i + core.util.Hash.unit(h), fz = bz + j + core.util.Hash.unit(core.util.Hash.mix(h));
            double d = (fx - px) * (fx - px) + (fz - pz) * (fz - pz);
            if (d < d1) { d2 = d1; c2 = c1; cx2 = ax; cz2 = az; d1 = d; c1 = h; ax = fx; az = fz; }
            else if (d < d2) { d2 = d; c2 = h; cx2 = fx; cz2 = fz; }
        }
        double border = (d2 - d1) / (2 * Math.hypot(cx2 - ax, cz2 - az)) * MESA_PATCH;   // blocks to the border
        double own = levelTop(x, z, g, MESA_STEP_MAX * core.util.Hash.unit(core.util.Hash.mix(c1)), hill);
        double next = levelTop(x, z, g, MESA_STEP_MAX * core.util.Hash.unit(core.util.Hash.mix(c2)), hill);
        // A higher table next door comes down to this one in a steep slope too, not a wall.
        double top = Math.max(own, next - MESA_SLOPE * border);
        return Math.max(g, top + MESA_KEEP * (g - top));
    }

    /**
     * The table over ground g with the levels shifted by off: the next level up,
     * or, on the first part of a step's climb, a steep slope up to it (the user,
     * 2026-12-07: "the steps still climb in a perfect 90º slope, let them climb
     * similarly to how they do in vanilla"): MESA_SLOPE blocks up per block
     * across, so its width is the step / MESA_SLOPE, from how fast the hill
     * under it climbs (hill, blocks per block).
     */
    private double levelTop(double x, double z, double g, double off, double hill) {
        double[] lv = mesaLevels();
        // Jagged walls: where a column goes up to the next level wanders with small-scale noise, so the
        // wall has notches, buttresses and spurs instead of following the hill's smooth contour
        // (the user, 2026-12-07: "the walls are too flat").
        // Moved MESA_JAG blocks across at most (as height: the hill's climb over that), so on gentle ground
        // the noise does not climb faster than the hill and squeeze the step's slope into a wall.
        double h = g - off + MESA_JAG * hill * Noise.fbm(seed + 0x4D455344L, x / 16.0, z / 16.0, 2);
        int lo = 1, hi = lv.length - 1;
        while (lo < hi) {                                   // the lowest level >= h
            int mid = (lo + hi) >>> 1;
            if (lv[mid] >= h) hi = mid; else lo = mid + 1;
        }
        double up = lv[lo], down = lv[lo - 1], step = up - down;
        double climb = Math.min(step, hill * step / MESA_SLOPE);   // the hill's climb under the slope
        double top = h - down < climb ? down + step * (h - down) / climb : up;
        // Tops not dead flat: a gentle swell of +-MESA_ROLL blocks over about 60 (the user, 2026-12-07:
        // "the top of them completely flat, there should be some difference").
        return top + off + MESA_ROLL * Noise.fbm(seed + 0x4D455345L, x / 60.0, z / 60.0, 2);
    }

    /** Size (blocks) of the patches whose mesa levels are shifted together; how far (blocks of height) the walls' line wanders; the tops' swell; the walls' slope, blocks up per block across (about 63 degrees) (mesaHeight). */
    static final double MESA_PATCH = 250, MESA_JAG = 8, MESA_ROLL = 3, MESA_EDGE_JAG = 9, MESA_SLOPE = 2;

    private volatile double[] mesaLevels;

    private double[] mesaLevels() {
        double[] lv = mesaLevels;
        if (lv != null) return lv;
        java.util.List<Double> l = new java.util.ArrayList<>();
        double y = settings.minY - MESA_STEP_MAX * core.util.Hash.unit(core.util.Hash.of(seed, 0x4D455341L, 0L));
        for (long i = 1; y <= settings.maxY + MESA_STEP_MAX; i++) {
            l.add(y);
            y += MESA_STEP_MIN + (MESA_STEP_MAX - MESA_STEP_MIN) * core.util.Hash.unit(core.util.Hash.of(seed, 0x4D455341L, i));
        }
        l.add(y);
        lv = new double[l.size()];
        for (int i = 0; i < lv.length; i++) lv[i] = l.get(i);
        return mesaLevels = lv;
    }

    /**
     * The ground at (x, z) with the mesas, for /resonic map (ParamMap), which
     * draws the region's ground, not the chunks': y stepped if the game picks
     * badlands there (no fades: a map pixel is several blocks).
     */
    public double mapGround(double x, double z, double y) {
        return mapBadlands(x, z, y) ? mesaOnVolcanoes(regionAt(x, z), x, z, y) : y;
    }

    /** Whether the game picks badlands at (x, z) over ground y, as mesas tests it (before its smoothing), for /resonic map. */
    public boolean mapBadlands(double x, double z, double y) {
        if (!settings.plateContinents || y < settings.seaLevel) return false;
        Region r = regionAt(x, z);
        if (r.temp == null) return false;
        double u = r.toU(x), v = r.toV(z);
        if (r.temperature(u, v) - altitudeCooling(Math.max(0, r.smoothHeight(u, v)) / settings.yScale) < hotFrom() - 0.1) return false;
        return hotKind(climate((int) Math.floor(x), (int) Math.floor(z))) == 2;
    }

    /**
     * The climate the game picks biomes from (the mod's climate density): as
     * climate, but a column raised onto a mesa (ColumnPatch.mesa) is badlands
     * whatever its own climate says (the user, 2026-12-07: "delete small
     * patches of other biomes from the plateaus (low ground can stay as is)"),
     * and so is a small desert patch badlands enclose (enclosedDesert). Its values are moved just inside vanilla's badlands cells: the hottest
     * band, erosion bins 0-3, inland, out of the river slice; humidity and the
     * rest keep picking which badlands. (climate itself stays as it was: the
     * mesas are laid from it.)
     */
    public ClimateSample gameClimate(int x, int z) {
        ClimateSample c = climate(x, z);
        if (!settings.plateContinents || !c.land || c.temperature < 0.3) return c;      // far from any hot land: no mesa
        int kind = hotKind(c);
        if (kind == 2) return c;
        ColumnPatch p = chunk(x >> 4, z >> 4);
        if (!p.mesa[p.index(x, z)] && !(kind == 1 && enclosedDesert(x >> 2, z >> 2))) return c;
        c.temperature = Math.max(c.temperature, 0.56);
        if (c.erosion >= 0.05) c.erosion = -0.1;
        if (Math.abs(c.weirdness) < 0.05) c.weirdness = c.weirdness < 0 ? -0.06 : 0.06;
        c.continentalness = Math.max(c.continentalness, BADLANDS_CONT);
        return c;
    }

    /**
     * 2 if the game picks badlands from this climate (vanilla's table), 1 desert, 0 anything else.
     * Erosion bins 2-3 are badlands only from mid-inland on (BADLANDS_CONT); near-inland they are desert.
     */
    public static int hotKind(ClimateSample c) {
        if (!c.land || c.temperature < 0.55 || Math.abs(c.weirdness) < 0.05 || c.continentalness < -0.11) return 0;
        if (c.erosion < 0.05) return c.continentalness >= BADLANDS_CONT || c.erosion < -0.375 ? 2 : 1;
        return c.erosion < 0.45 ? 1 : 0;
    }

    /** Vanilla's mid-inland continentalness, from which its table gives badlands for erosion bins 2-3 (a hair over 0.03). */
    static final double BADLANDS_CONT = 0.031;

    /** Continentalness from which vanilla's table gives peaks for erosion bin 0 in the high slice (mid-inland); below it, slopes. */
    static final double PEAKS_CONT = 0.031;

    /** Biggest desert patch (blocks of area) turned into badlands when badlands enclose it all round. */
    static final int ENCLOSED_DESERT_MAX = 8000;   // 5000 until the user, 2026-12-15: "make it remove areas big enough so it removes this patch"
    /** Other land in such a patch (specks of savanna, plains, a river's slice) at most this many quart cells (4 blocks) across from its desert. */
    static final int ENCLOSED_SPECK = 4;
    private final java.util.concurrent.ConcurrentHashMap<Long, Boolean> enclosedDeserts = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * True if the desert at quart cell (qx, qz) (4 x 4 blocks, as the game
     * samples biomes) is part of a patch under ENCLOSED_DESERT_MAX blocks that
     * touches only badlands (mesa tops too) round its edge, no other biome, river or water
     * (the user, 2026-12-08: "if a patch of desert smaller than 5000m2 spawns
     * completely enclosed by badland type biomes, translate it into one of
     * those"; -7166475823733698507 near 1254 583). A flood fill over quart
     * cells of climate; the answer is kept for every cell of the patch (one
     * fill per patch; a big desert stops at the limit).
     */
    private boolean enclosedDesert(int qx, int qz) {
        long key0 = ((long) qx << 32) ^ (qz & 0xFFFFFFFFL);
        Boolean known = enclosedDeserts.get(key0);
        if (known != null) return known;
        // Specks of other biomes in it (the user, 2026-12-15, seed -1822366109 at 10 78 77: "u can ignore the
        // small patches of green that humidity brings in, this should still count as encircled regardless";
        // a river's slice too): the fill goes on through other land up to ENCLOSED_SPECK cells from the
        // desert; farther (a real neighbour, not a speck), or the sea, and the patch is not enclosed. Specks
        // keep their own biome (only desert is turned to badlands).
        int max = ENCLOSED_DESERT_MAX / 16, deserts = 0, others = 0;
        java.util.HashMap<Long, Integer> seen = new java.util.HashMap<>();
        java.util.ArrayDeque<long[]> todo = new java.util.ArrayDeque<>();   // {qx, qz, cells of other land from the desert}; 0-1 BFS
        java.util.ArrayList<Long> patch = new java.util.ArrayList<>();
        seen.put(key0, 0); todo.add(new long[]{qx, qz, 0});
        boolean enclosed = true;
        while (!todo.isEmpty() && enclosed) {
            long[] q = todo.pollFirst();
            long kq = ((long) q[0] << 32) ^ (q[1] & 0xFFFFFFFFL);
            if (seen.get(kq) < q[2]) continue;   // reached closer since
            patch.add(kq);
            if (q[2] == 0) deserts++; else others++;
            if (deserts >= max || others >= max) { enclosed = false; break; }
            for (int d = 0; d < 4; d++) {
                long nx = q[0] + (d == 0 ? 1 : d == 1 ? -1 : 0), nz = q[1] + (d == 2 ? 1 : d == 3 ? -1 : 0);
                long key = (nx << 32) ^ (nz & 0xFFFFFFFFL);
                int bx = (int) nx << 2, bz = (int) nz << 2;
                ClimateSample c = climate(bx, bz);
                int k = hotKind(c);
                if (k != 2) { ColumnPatch p = chunk(bx >> 4, bz >> 4); if (p.mesa[p.index(bx, bz)]) k = 2; }   // a mesa top is badlands (gameClimate)
                if (k == 2) continue;
                if (k == 0 && !c.land) { enclosed = false; break; }
                long run = k == 1 ? 0 : q[2] + 1;
                if (run > ENCLOSED_SPECK) { enclosed = false; break; }
                Integer was = seen.get(key);
                if (was != null && was <= run) continue;
                seen.put(key, (int) run);
                if (run == 0) todo.addFirst(new long[]{nx, nz, 0}); else todo.addLast(new long[]{nx, nz, run});
            }
        }
        if (enclosedDeserts.size() > 1 << 18) enclosedDeserts.clear();
        // A failed fill stopped early: only the cells it reached are surely in a patch that is not enclosed.
        for (long k : patch) enclosedDeserts.put(k, enclosed);
        return enclosed;
    }

    /** Mesa levels' spacing (blocks of height between flat tops) and the share of the hill's slope a top keeps. */
    static final double MESA_STEP_MIN = 30, MESA_STEP_MAX = 66, MESA_KEEP = 0.025;   // steps 10 .. 22 until the user, 2026-12-07: "double the step height"; 20 .. 44 until 2026-12-08: "50% higher"; KEEP 0.1, then 0.05, until "twice as flat" (twice)
    /** Where the mesas end: the share of badlands cells round the column, and blocks from water (a fade over 0.35 .. 0.85 and 4.8 .. 24, as dunes, until 2026-12-07). */
    static final double MESA_EDGE = 0.6, MESA_WATER_FROM = 4.8;
    /** Blocks round a chunk the badlands' edge is looked for (mesas): the highest step over MESA_SLOPE. */
    static final int MESA_REACH = 36;   // MESA_SLOPE * MESA_REACH must top MESA_STEP_MAX, or edges end in a wall

    /** Rows of dunes this far apart on average, blocks (the user, 2026-12-06: the waves "4x as wide"); heights DUNE_H_MIN .. DUNE_H_MAX (2x the first, the user; then 1.5x that, the user, 2026-12-07). */
    static final double DUNE_LEN = 224, DUNE_H_MIN = 9, DUNE_H_MAX = 30;   // 112 until the user, 2026-12-07: "make dunes horizontal scale 2x"

    /** Share of a dune's length that is its windward slope (the rest is the slip face). */
    static final double DUNE_STOSS = 0.72;
    /** Spacing of the desert test (WorldModel.climate) round a chunk, blocks (dunes). */
    static final int DUNE_GRID = 8;
    static final double DUNE_HOT_FADE = 0.05, DUNE_RELIEF = 14, DUNE_ELEV = 45, DUNE_WATER = 24, DUNE_SHORE = 10;

    /**
     * True if the column at block (x, z) is river or lake water (not sea) at
     * least 1 block in from its edge. Works from the river lines, not the
     * chunk, so it is cheap enough to test whole structure footprints (about
     * a microsecond); it misses the shore's last block or two where a river
     * cut moves it (see RiverRasterizer.innerWaterLevel).
     */
    public boolean inlandWaterAt(int x, int z) {
        return inlandWaterAt(x, z, 1.0);
    }

    /** As inlandWaterAt, water at least `margin` blocks in from its edge (a creek narrower than twice that has none). */
    public boolean inlandWaterAt(int x, int z, double margin) {
        double wx = x + 0.5, wz = z + 0.5;
        Region r = regionAt(wx, wz);
        return r.rasterizer.waterLevelInside(wx, wz, true, true, margin) != core.rivers.SealPass.NONE;
    }

    // ------------------------------------------------------------------------
    // Biomes
    // ------------------------------------------------------------------------

    /**
     * Surface biome at a block column. Does not need the chunk: works from the
     * region's smooth fields, about 300 ns. (So /locate and structure placement
     * can probe far-away positions cheaply.)
     */
    public BiomeId surfaceBiome(int x, int z) {
        double wx = x + 0.5, wz = z + 0.5;
        Region r = regionAt(wx, wz);
        return surfaceBiome(r, wx, wz, r.smoothHeight(r.toU(wx), r.toV(wz)));
    }

    private BiomeId surfaceBiome(Region r, double wx, double wz, double base) {
        double u = r.toU(wx), v = r.toV(wz);
        double ys = settings.yScale;
        double gx = wx / r.cell, gz = wz / r.cell;                 // global node coordinates
        // A little dither so biome borders are not perfectly smooth curves.
        double seaTemp = r.temperature(u, v) + 0.035 * Noise.simplex(seed + 61, gx / 3.0, gz / 3.0);
        double humidity = r.bilinear(r.humid, u, v, 0.7f) + 0.03 * Noise.simplex(seed + 62, gx / 3.0, gz / 3.0);
        double cont = r.bilinear(r.cont, u, v, -1.5f);
        double relief = r.bilinear(r.relief, u, v, 0f) / ys;
        boolean water = false;
        int lake = r.lakeAt(u, v);
        if (lake >= 0 && base < r.net.lakeLevel[lake]) water = true;
        else if (base >= 0 && r.inRiver(wx - r.originX, wz - r.originZ, 2.5)) water = true;
        // Variant patches: cellular noise, about 56 nodes (900 blocks at scale 1) across, warped.
        double warp = 0.3 * Noise.simplex(seed + 63, gx / 40.0, gz / 40.0);
        long variant = Noise.cellId(seed + 64, gx / 56.0 + warp, gz / 56.0 - warp);
        if (!water && r.bilinear(r.mushroom, u, v, 0f) > MUSH_MASK && base > -MUSH_SHALLOW * ys) return BiomeId.MUSHROOM_FIELDS;
        return BiomeClassifier.surface(seaTemp, humidity, base / ys, relief, cont, water, variant);
    }

    /** Biome at a block position, including cave biomes underground. */
    public BiomeId biome(int x, int y, int z) {
        double wx = x + 0.5, wz = z + 0.5;
        Region r = regionAt(wx, wz);
        double u = r.toU(wx), v = r.toV(wz);
        double base = r.smoothHeight(u, v);
        double surfaceY = settings.seaLevel - 1 + base;
        double below = surfaceY - y;
        if (below >= 24 && base > 0) {
            double gx = wx / r.cell, gz = wz / r.cell;
            double n1 = Noise.fbm(seed + 71, gx / 14.0, gz / 14.0 + y / (14.0 * r.cell), 2);
            double n2 = Noise.fbm(seed + 72, gx / 20.0, gz / 20.0, 2);
            double depthFraction = below / Math.max(1.0, surfaceY - settings.minY);
            BiomeId cave = BiomeClassifier.cave(r.bilinear(r.humid, u, v, 0.7f), base / settings.yScale,
                r.bilinear(r.cont, u, v, -1.5f), below, depthFraction, n1, n2);
            if (cave != null) return cave;
        }
        return surfaceBiome(r, wx, wz, base);
    }

    // ------------------------------------------------------------------------
    // Values for the vanilla climate router slots
    // ------------------------------------------------------------------------

    /*
     * THIS IS WHERE BIOMES ARE DECIDED. The mod's biome source is vanilla's
     * climate table (or a modded / datapack one); it looks biomes up with the
     * five values below plus depth. So "more swamp", "less pale garden" and so
     * on are changed here, by changing which climate a place reports, never by
     * naming biomes. Modded biomes that sit in the same part of the table
     * follow automatically.
     *
     * Vanilla's table (OverworldBiomeBuilder, 1.21.11), bin limits:
     *   temperature      -0.45  -0.15  0.2  0.55          (5 bins, frozen .. hot)
     *   humidity         -0.35  -0.1   0.1  0.3           (5 bins, arid .. soaked)
     *   continentalness  < -1.05 mushroom, < -0.455 deep ocean, < -0.19 ocean,
     *                    < -0.11 coast, < 0.03 near, < 0.3 mid, else far inland
     *   erosion          -0.78 -0.375 -0.2225 0.05 0.45 0.55   (bins 0..6)
     *                    0-1 mountains, 2 plateaus, 3-4 ordinary land,
     *                    5 windswept, 6 swamps
     *   |weirdness|      < 0.05 valley (rivers), < 0.267 low, < 0.4 mid,
     *                    < 0.567 high, < 0.767 peaks   ("slices" by altitude)
     *   sign(weirdness)  negative = normal biome, positive = variant biome
     */

    /** Values in vanilla's parameter conventions. */
    public static final class ClimateSample {
        public double temperature, humidity, continentalness, erosion, weirdness;
        // Kept for the underground adjustments (humidityAt / continentalnessAt).
        double coreHumid, coreCont, surfaceY, gx, gz, cell;
        boolean land;
    }

    private static final double[] TEMP_KNOTS = {-1, -1, -0.55, -0.45, -0.2, -0.15, 0.2, 0.2, 0.45, 0.55, 1, 1};
    /**
     * Bigger deserts and badlands (biomesV2; the user, 2026-11-26: "give some
     * area of savannas to deserts/mesas so they get bigger"): the hot band
     * starts at sea-level temperature HOT_FROM_V2 instead of 0.45, so the
     * warmer part of the savanna band becomes desert, or badlands on hills.
     * Only the biome changes: the climate itself (evaporation, so how many
     * rivers there are) is untouched, and big rivers still cool the land
     * beside them back to savanna (RIVER_COOLING): the oases.
     * Rejected before it: a slower temperature wobble in hot themes, which
     * dried out hot islands' rivers.
     */
    private static final double HOT_FROM_V2 = 0.35;
    private static final double[] TEMP_KNOTS_V2 = {-1, -1, -0.55, -0.45, -0.2, -0.15, 0.2, 0.2, HOT_FROM_V2, 0.55, 1, 1};
    /** Core humidity 0..1 to vanilla's bins. Shifting these knots changes how much land each humidity bin gets. */
    private static final double[] HUMID_KNOTS = {0, -1, 0.15, -0.35, 0.30, -0.1, 0.52, 0.1, 0.71, 0.3, 1, 1};
    /**
     * The same for ordinary land (lowlands and hills: vanilla's "middle"
     * biomes) in the cool and temperate bins, where plains and forest held
     * the middle of the range (the user: 40 % less plains and forest, their
     * room to the other biomes). Set from the distribution of the humidity
     * the biome table sees (core humidity plus patches; HumidHist, scratch
     * tool, 3 seeds) so that plains and forest each get 40 % less land than
     * before the patches and these knots:
     *   temperate: flower forest / sunflower plains < 0.20 (was 0.15), plains
     *   < 0.305 (0.30), forest < 0.43 (0.52), birch / old growth birch < 0.68
     *   (0.71), then dark forest: about 21 / 13 / 15 / 30 / 22 % (were about
     *   10 / 21 / 24 / 29 / 16);
     *   cool: plains < 0.19 (0.30), forest < 0.29 (0.52), taiga < 0.57
     *   (0.71), then old growth spruce / pine taiga: about 24 / 14 / 30 / 32 %
     *   (were 40 / 23 / 17 / 20).
     * Plateaus, slopes and the other climates keep HUMID_KNOTS (meadows and
     * cherry groves stay as they were).
     * Then plains back up (the user, 2026-12-07: borderstats had plains at
     * 4.46 % of the area against vanilla's 10.96, taiga, old-growth taiga, dark
     * forest and birch well over vanilla's; "bump plains to around 7%"). The
     * distribution had moved since (HumBins, scratch tool, 20 seeds): cool
     * lowland was plains / forest / taiga / old growth about 9 / 12 / 38 / 41 %,
     * temperate flower forest / plains / forest / birch / dark forest about
     * 9 / 15 / 22 / 30 / 24 %. Now cool plains < 0.30 (was 0.19), forest
     * < 0.40, taiga < 0.65: about 25 / 12 / 30 / 33 %; temperate plains < 0.33
     * (0.305), forest < 0.46, birch < 0.70: about 9 / 18 / 23 / 28 / 22 %.
     */
    private static final double[] HUMID_KNOTS_TEMPERATE = {0, -1, 0.20, -0.35, 0.33, -0.1, 0.46, 0.1, 0.70, 0.3, 1, 1};
    private static final double[] HUMID_KNOTS_COOL = {0, -1, 0.15, -0.35, 0.30, -0.1, 0.40, 0.1, 0.65, 0.3, 1, 1};
    private static final double[] SEA_CONT_KNOTS = {-90, -1.0, -28, -0.455, 0, -0.19};
    private static final double[] LAND_CONT_KNOTS = {0, -0.19, 0.05, -0.11, 0.2, 0.03, 0.5, 0.3, 1, 0.8};
    /** Lowlands (below 25): relief (base blocks between neighbouring nodes) to erosion bins 4 and 3. */
    private static final double[] LOW_EROSION_KNOTS = {0, 0.44, 6, 0.2, 9, 0.04, 20, -0.2};
    /** Hills (25 .. 50): bin 4, the steeper half bin 3 (which is where hot inland hills become badlands). */
    private static final double[] HILL_EROSION_KNOTS = {0, 0.4, 14, 0.1, 20, -0.1};

    /** Relief (base blocks between neighbouring nodes) above which high ground is windswept (see climate). */
    static final double WINDSWEPT_RELIEF = 21;
    /** Upper end of vanilla's frozen temperature bin. */
    static final double FROZEN_TEMPERATURE = -0.45;

    /**
     * Humidity patches for biomes only (the user: plains and forest filled
     * the inland temperate land; cut them by 40 % and give the room to dark
     * forest, old growth taiga, birch, flower forest, sunflower plains ...).
     * Core humidity 0..1 is cut into vanilla's five bins at 0.15 / 0.30 /
     * 0.52 / 0.71 (HUMID_KNOTS), and plains and forest take the middle two
     * (cool climate: the lower three). Noise BIOME_PATCH strong (fbm, two
     * octaves, the larger BIOME_PATCH_SIZE nodes across: about 500 blocks at
     * xz scale 1) moves land out of them into drier patches (flower forest,
     * sunflower plains) and wetter ones (birch, dark forest, taiga, old
     * growth taiga), inland as near the coast.
     */
    static final double BIOME_PATCH = 0.4, BIOME_PATCH_SIZE = 32.0;

    /**
     * Moisture from big rivers (see climate, RiverNetwork.riverMoisture, 0..1):
     * up to RIVER_HUMIDITY more humidity (core units, before the bin knots),
     * and the temperature pulled down by up to RIVER_COOLING, but only above
     * RIVER_COOL_FLOOR (the warm band), so it only ever turns hot land warm,
     * never temperate land cool. A 20-creek river at its bank (0.33): 0.15
     * more humidity, 0.17 cooler, enough for the cooler deserts; 80+ creeks
     * (1): 0.45 and 0.5, enough for any desert right by the water.
     */
    static final double RIVER_HUMIDITY = 0.45, RIVER_COOLING = 0.5, RIVER_COOL_FLOOR = 0.5;
    /** Size of the moist blobs near rivers (blocks; fbm, two octaves). */
    static final double RIVER_BLOB = 18.0;

    /**
     * Size of the regions of one biome blend distance (blocks at xz scale 1):
     * noise about this wide (carve size: 2176, straightness: 2560). Was 2400;
     * the user wanted it to change twice as fast.
     */
    static final double BLEND_FIELD_SIZE = 1200.0;

    /**
     * Biome blend distance at world (wx, wz), 0 .. settings.biomeBlend blocks
     * (see climate). The user, 2026-11-19: regional, like carve size and
     * temperature, not one value for the whole map. Simplex noise scaled so
     * that about a tenth of the land sits at each end (sharp borders at 0,
     * the full setting at the top) and the rest is spread between; so the
     * setting is now the largest distance, and the average is about half of
     * it. (Rejected: setting = average, with the top at twice the setting:
     * 50 blocks of blend at the default reached across whole small biomes.)
     */
    public double biomeBlendAt(double wx, double wz) {
        double max = settings.biomeBlend;
        if (max <= 0) return 0;
        double size = BLEND_FIELD_SIZE * settings.xzScale;
        double f = 0.5 + 1.0 * Noise.simplex(seed + 69, wx / size, wz / size);   // simplex spans about +-0.66: 10 % clipped at each end
        return max * (f < 0 ? 0 : (f > 1 ? 1 : f));
    }

    /** Half the distance over which a setting's slope is measured for the biome blend (blocks). */
    static final double BLEND_STEP = 8.0;
    /**
     * Pale garden only this many blocks inside its climate (see climate,
     * biomesV2). A patch keeps some garden only if it is about 2 x this
     * across: 50 at first (about 10,000 m2), then 110 (the user, 2026-11-26:
     * "make the min size for pale forests 40k area"; a disc of 40,000 m2 is
     * about 113 blocks in radius).
     */
    static final double PALE_MARGIN = 110.0;
    /** The same for pale garden on highlands (vanilla's plateau row; see climate). */
    static final double PLATEAU_PALE_MARGIN = 110.0;   // PaleBins, 20 seeds: pale samples 24 -> 12 (50 blocks: 16)
    /** Limits of vanilla's temperature and humidity bins (see the table above ClimateSample). */
    static final double[] TEMP_LIMITS = {-0.45, -0.15, 0.2, 0.55}, HUMID_LIMITS = {-0.35, -0.1, 0.1, 0.3};
    /** Variant patches (of 10) in the jungle band and where highlands can be cherry groves (3 elsewhere); the jungle band's sparse fringe, humidity over its lower limit. */
    static final int JUNGLE_VARIANTS = 6, CHERRY_VARIANTS = 7;
    static final double SPARSE_FRINGE = 0.05;
    /** Swamp: relief below, altitude below (base blocks / y scale), core continentalness and humidity above these (climate). */
    static final double SWAMP_RELIEF = 2.0, SWAMP_ELEV = 12, SWAMP_CONT = 0.05, SWAMP_HUMID = 0.52;
    /** Badlands ground (hot land): altitude (with dither) and relief above these (climate). */
    static final double BADLANDS_ELEV = 22, BADLANDS_RELIEF = 3.0;   // ELEV 15 until 2026-12-05 (the user: "perhaps a bit more desert"; low hot hills stay desert)

    /** The biome blend's blob noise at world (wx, wz), 0 .. 1: the river humidity's (RIVER_BLOB, two octaves). */
    private static double blendNoise(long s, double wx, double wz) {
        return Noise.clamp(0.5 + 0.75 * Noise.fbm(s, wx / RIVER_BLOB, wz / RIVER_BLOB, 2), 0, 1);
    }

    /** Share of the land that takes the other side's setting at d blocks from a border: 1/2 on it, 0 from `blend` out. */
    static double blendCover(double d, double blend) {
        return 0.5 * (1.0 - Noise.smoothstep(0, blend, d));
    }

    /**
     * Biome blend of one setting (see climate): value p, its slope g per
     * block, the limits where its biomes change, the blend distance and the
     * blob noise u. Returns p, or, in the blobs, p mirrored across the
     * nearest limit (the value as far on the other side; kept short of the
     * limit after that, so it lands in the neighbouring bin only).
     */
    static double blendFlip(double p, double g, double[] limits, double blend, double u) {
        if (!(g > 1e-9)) return p;
        int k = 0;
        for (int i = 1; i < limits.length; i++) if (Math.abs(limits[i] - p) < Math.abs(limits[k] - p)) k = i;
        double gap = Math.abs(limits[k] - p);
        double cover = blendCover(gap / g, blend);
        boolean below = p < limits[k];
        if ((below ? u : 1 - u) >= cover) return p;
        double m = 2 * limits[k] - p, eps = 1e-3;
        if (below) {
            double next = k + 1 < limits.length ? limits[k + 1] - eps : Double.MAX_VALUE;
            return Math.min(Math.max(m, limits[k] + eps), next);
        }
        double prev = k > 0 ? limits[k - 1] + eps : -Double.MAX_VALUE;
        return Math.max(Math.min(m, limits[k] - eps), prev);
    }

    /** Size of the gradient from the values BLEND_STEP blocks east, west, south and north, per block. */
    private static double slope(double e, double w, double s, double n) {
        return Math.hypot(e - w, s - n) / (2 * BLEND_STEP);
    }

    /**
     * The blended settings without the small dither at world (wx, wz): f[0]
     * sea-level temperature, f[1] biome humidity (humidity plus patches),
     * f[2] humidity, f[3] continentalness, f[4] relief and f[5] altitude
     * (both in base blocks / y scale). For their slopes (biome blend, climate).
     */
    private void climateFields(double wx, double wz, double[] f) {
        Region r = regionAt(wx, wz);
        double u = r.toU(wx), v = r.toV(wz);
        f[0] = r.temperature(u, v);
        f[2] = r.bilinear(r.humid, u, v, 0.7f);
        f[1] = f[2] + biomePatches(wx / r.cell, wz / r.cell);
        f[3] = r.bilinear(r.cont, u, v, -1.5f);
        f[4] = r.bilinear(r.relief, u, v, 0f) / settings.yScale;
        f[5] = r.smoothHeight(u, v) / settings.yScale;
    }

    /**
     * Is the swamp zone (the plain tests: SWAMP_RELIEF, SWAMP_ELEV, SWAMP_CONT, SWAMP_HUMID)
     * round (wx, wz) big enough: at least SWAMP_NEAR_MIN of the point and 8 points
     * SWAMP_NEAR blocks round it pass. The blend still scatters a swamp's edge.
     */
    private boolean swampAround(double wx, double wz) {
        double[] f = new double[FIELDS];
        int pass = 0;
        for (int k = -1; k < 8; k++) {
            double px = wx, pz = wz;
            if (k >= 0) { double an = k * Math.PI / 4; px += SWAMP_NEAR * Math.cos(an); pz += SWAMP_NEAR * Math.sin(an); }
            climateFields(px, pz, f);
            if (f[4] < SWAMP_RELIEF && f[5] < SWAMP_ELEV && f[3] > SWAMP_CONT && f[2] > SWAMP_HUMID) pass++;
            if (pass >= SWAMP_NEAR_MIN) return true;
            if (pass + (7 - k) < SWAMP_NEAR_MIN) return false;
        }
        return false;
    }

    /** swampAround: ring radius, blocks, and how many of the 9 points must be swamp. */
    static final double SWAMP_NEAR = 32;
    static final int SWAMP_NEAR_MIN = 4;
    /** Number of settings climateFields gives. */
    private static final int FIELDS = 6;

    /**
     * Blocks from the limit of a test "value above (or below) limit", whose
     * value has slope g per block: positive where the test passes, negative
     * where it fails. Combine the tests of a zone with the smallest (the zone
     * ends at the first test to fail; outside, the worst failure is taken,
     * which overstates the distance a little where two fail at once).
     */
    static double testDistance(double value, double limit, boolean above, double g) {
        double gap = above ? value - limit : limit - value;
        if (g > 1e-9) return gap / g;
        return gap > 0 ? Double.MAX_VALUE : -Double.MAX_VALUE;
    }

    /**
     * Biome blend of a zone given its distance (testDistance): inside, blobs
     * leave it; outside, blobs join it; as blendFlip, each side at its own end
     * of the noise u.
     */
    static boolean blendZone(double distance, double blend, double u) {
        boolean in = distance > 0;
        return ((in ? 1 - u : u) < blendCover(Math.abs(distance), blend)) != in;
    }

    /** Humidity added for the biome table at global node coordinates (gx, gz), see BIOME_PATCH. */
    double biomePatches(double gx, double gz) {
        return BIOME_PATCH * Noise.fbm(seed + 65, gx / BIOME_PATCH_SIZE, gz / BIOME_PATCH_SIZE, 2);
    }

    /** Stony shore (cliff coasts, see climate): the middle of vanilla's coast band, and erosion bin 2 (rough ground). */
    static final double STONY_CONTINENTALNESS = -0.15, STONY_EROSION = -0.3;
    /** Mushroom islands: continentalness for vanilla's mushroom fields, where the island mask exceeds MUSH_MASK, out into water MUSH_SHALLOW deep. */
    static final double MUSH_CONTINENTALNESS = -1.12, MUSH_MASK = 0.0, MUSH_SHALLOW = 6;
    /** Ground below this (base blocks above sea level) at the foot of a cliff is a beach, above it rock (stony shore). */
    static final double BEACH_TOP = 2.5;
    /** Water of a delta's zone (Deltas) up to this deep (base blocks) takes the delta's biome instead of the ocean's. */
    static final double DELTA_WATER_DEPTH = 2.5;
    /** Swamp patches on delta land: blobs about DELTA_SWAMP_BLOB blocks across, the noise under DELTA_SWAMP_CUT (calibrated to about 20 % of the land). */
    static final double DELTA_SWAMP_BLOB = 24.0, DELTA_SWAMP_CUT = 0.31;   // 0.25 gave 13 % (seeds 0, 2026)   // 5 at first: the delta biomes spread too far (the user)

    /** The beach biome reaches this many blocks into the sea (see climate). */
    static final double BEACH_OFFSHORE = 12.0;

    /**
     * Is there land (ground over the sea) within `blocks` of (u, v)? Sampled in 8
     * directions at a quarter, half, three quarters and all of the distance. For
     * the offshore beach (WorldSettings.realShoreBeaches): its distance to the
     * shore is depth over the sea floor's slope, and where a shallow shelf drops
     * off (a delta's front) the slope alone made a beach strip out in the sea (the
     * user, 2026-11-28, seed 2894878114590335368 at -893 1103: "a thin line of beach
     * biome", 4 to 6 blocks wide, between the delta and deep ocean).
     */
    private static boolean landWithin(Region r, double u, double v, double blocks) {
        for (int q = 1; q <= 4; q++) {
            double d = blocks * q / 4.0 / r.cell;                              // in node units
            for (int a = 0; a < 8; a++) {
                double ang = a * Math.PI / 4.0;
                if (r.smoothHeight(u + d * Math.cos(ang), v + d * Math.sin(ang)) >= 0) return true;
            }
        }
        return false;
    }
    /** ... but never into water deeper than this (base blocks). */
    static final double BEACH_MAX_DEPTH = 6.0;

    /** Largest cooling by altitude (temperature units; the warm band is 0.25 wide). */
    static final double MAX_ALTITUDE_COOLING = 0.35;

    /**
     * Highest water level (blocks above the top sea water block) that gets the
     * river biome. Minecraft cools every biome by 0.05 per 40 blocks above
     * sea level + 17, give or take 8 blocks of noise, and water freezes below
     * 0.15: the river biome is 0.5 warm, so its surface froze from y =
     * sea level + 297 - 8 up (level 290; tall worlds only), even where the land
     * around was warm and stayed green. Above this the water keeps the land
     * biome, so it freezes exactly where the land around does.
     * (Rejected: a mixin making river water never freeze; rivers between snowy
     * slopes would then stay open too.)
     */
    static final int RIVER_BIOME_MAX_ABOVE_SEA = 288;

    /**
     * How much colder a place is than sea level, from its altitude in base
     * blocks. Starts at the classic rate (1/190 per block, BiomeClassifier.LAPSE)
     * and levels off at MAX_ALTITUDE_COOLING, so it never gets warmer going up.
     * Why it levels off: with a straight rate every peak (125+ blocks) was at
     * least 0.66 colder than sea level, more than the whole warm band, so the
     * table's warm-peak biome (stony peaks) never appeared (measured: 0 % of
     * peaks; with this curve about 11 %, from mountains in warm regions).
     */
    static double altitudeCooling(double elev) {
        if (elev <= 0) return 0;
        double scale = MAX_ALTITUDE_COOLING / BiomeClassifier.LAPSE;     // same slope as LAPSE at sea level
        return MAX_ALTITUDE_COOLING * (1.0 - StrictMath.exp(-elev / scale));
    }

    /** Vanilla temperature parameter from sea-level temperature and altitude (base blocks). */
    static double temperatureParam(double seaTemp, double elev) {
        return pl(seaTemp - altitudeCooling(elev), TEMP_KNOTS);
    }

    /** The same with this world's knots (TEMP_KNOTS_V2 with biomesV2). */
    private double tempParam(double seaTemp, double elev) {
        return pl(seaTemp - altitudeCooling(elev), settings.biomesV2 ? TEMP_KNOTS_V2 : TEMP_KNOTS);
    }

    /**
     * The walls beside deep water that caves may not open (the user, 2026-12-12: "dont let
     * caves breach waterfalls"): the shield's layer beside a river or lake is 12 blocks thick
     * at most (the mod's Shield), so a cave could open the face beside a waterfall, or the
     * wall of a deep lake, below that, and the water poured into it. Each column within
     * WALL_REACH blocks of water whose bed lies deeper than WALL_FROM under the column's
     * ground keeps solid down to a block under that bed (at most WALL_MAX under its ground).
     * Cached in p.wallY.
     */
    static final int WALL_REACH = 2, WALL_FROM = 10, WALL_MAX = 96;

    public short[] walls(ColumnPatch p) {
        short[] w = p.wallY;
        if (w != null) return w;
        w = new short[256];
        java.util.Arrays.fill(w, Short.MAX_VALUE);
        int cx = Math.floorDiv(p.x0, 16), cz = Math.floorDiv(p.z0, 16);
        ColumnPatch[] around = new ColumnPatch[9];
        for (int z = 0; z < 16; z++)
            for (int x = 0; x < 16; x++) {
                int i = (z << 4) | x, g = p.groundY[i], low = Integer.MAX_VALUE;
                for (int dz = -WALL_REACH; dz <= WALL_REACH; dz++)
                    for (int dx = -WALL_REACH; dx <= WALL_REACH; dx++) {
                        if (dx == 0 && dz == 0) continue;
                        int nx = x + dx, nz = z + dz, ax = nx < 0 ? 0 : nx > 15 ? 2 : 1, az = nz < 0 ? 0 : nz > 15 ? 2 : 1;
                        ColumnPatch q = ax == 1 && az == 1 ? p : around[az * 3 + ax];
                        if (q == null) q = around[az * 3 + ax] = chunk(cx + ax - 1, cz + az - 1);
                        int k = ((nz & 15) << 4) | (nx & 15);
                        if (q.hasWater(k) && q.groundY[k] < g - WALL_FROM) low = Math.min(low, q.groundY[k] - 1);
                    }
                if (low != Integer.MAX_VALUE) w[i] = (short) Math.max(low, g - WALL_MAX);
            }
        return p.wallY = w;
    }

    /** Is the land at (x, z) hot (desert and badlands climate, at its own height)? */
    public boolean isHot(double x, double z) {
        Region r = regionAt(x, z);
        if (r.temp == null) return false;
        double u = r.toU(x), v = r.toV(z);
        return r.temperature(u, v) - altitudeCooling(Math.max(0, r.smoothHeight(u, v)) / settings.yScale) >= hotFrom();
    }

    /** Sea-level temperature (less altitude cooling) from which land is hot: vanilla's hottest band, desert and badlands. */
    private double hotFrom() {
        return settings.biomesV2 ? HOT_FROM_V2 : 0.45;
    }

    /** Piecewise-linear function through (x0, y0, x1, y1, ...); constant outside. */
    static double pl(double x, double[] k) {
        if (x <= k[0]) return k[1];
        for (int i = 2; i < k.length; i += 2) {
            if (x <= k[i]) return k[i - 1] + (k[i + 1] - k[i - 1]) * (x - k[i - 2]) / (k[i] - k[i - 2]);
        }
        return k[k.length - 1];
    }

    public ClimateSample climate(int x, int z) {
        double wx = x + 0.5, wz = z + 0.5;
        Region r = regionAt(wx, wz);
        double u = r.toU(wx), v = r.toV(wz);
        double ys = settings.yScale;
        double base = r.smoothHeight(u, v);
        double gx = wx / r.cell, gz = wz / r.cell;
        // The same small dither surfaceBiome uses, so borders are not perfect contour lines.
        double d1 = Noise.simplex(seed + 61, gx / 3.0, gz / 3.0), d2 = Noise.simplex(seed + 62, gx / 3.0, gz / 3.0);
        double elev = base / ys;
        double elevD = elev + 3.0 * d1;                      // altitude used for zone borders
        double seaTemp = r.temperature(u, v) + 0.035 * d1;
        double humid = r.bilinear(r.humid, u, v, 0.7f) + 0.03 * d2;
        double patches = biomePatches(gx, gz);
        // Biome blend (biomeBlendAt, the user, 2026-11-19: biomes ended at a
        // line, "it is not like vegetation can exactly tell at which meter it
        // is less fit to survive in"; they should scatter like the river
        // humidity, by moving the settings that decide biomes, not biomes).
        // Done exactly like the river humidity (RiverNetwork.moistureAt):
        // a point either keeps its own value of a setting or takes the value
        // from the other side of the nearest border of that setting (blendFlip:
        // mirrored across the border's limit), all or nothing, where the blob
        // noise (the river's: RIVER_BLOB blocks, two octaves) is below the
        // cover: half the land on the line, falling smoothly to none at
        // `blend` blocks. Each side takes the other's value at opposite ends
        // of the noise, so blobs of each side reach into the other and never
        // simply swap places. The distance to a border is the setting's gap
        // to the limit over its slope here (measured BLEND_STEP blocks either
        // way). Blended: temperature, humidity (vanilla bins), the variant
        // patches (weirdness sign, e.g. jungle / bamboo jungle), and the
        // zones picked by tests on the ground: swamps (flat, low, inland and
        // humid) and badlands ground (high and steep enough), each zone as a
        // whole (blendZone; the user, 43794103714713242 at -6950 5000: the
        // mangrove swamp ended at the desert in a line, drawn by the swamp's
        // steepness test). Not blended: the ground itself (height,
        // steepness, water, coasts), the other kinds of land by altitude
        // (plateaus, slopes, peaks) and the cooling by altitude (the slope
        // leaves it out, so snow lines on mountains stay where the height
        // puts them).
        // Rejected, earlier versions: reading the climate up to `blend`
        // blocks away in a blobby direction (a domain warp: only bent the
        // border into a wavy line); then adding the blob noise to temperature
        // and humidity (the same on the line, but its 32-block blobs and the
        // unblended variant and swamp borders still read as lines).
        double blend = biomeBlendAt(wx, wz);
        double[][] nb = null;
        double uT = 0, uH = 0, uV = 0, uS = 0, uB = 0;
        if (blend > 0.5) {
            nb = new double[4][FIELDS];
            climateFields(wx + BLEND_STEP, wz, nb[0]);
            climateFields(wx - BLEND_STEP, wz, nb[1]);
            climateFields(wx, wz + BLEND_STEP, nb[2]);
            climateFields(wx, wz - BLEND_STEP, nb[3]);
            uT = blendNoise(seed + 67, wx, wz);
            uH = blendNoise(seed + 68, wx, wz);
            uV = blendNoise(seed + 74, wx, wz);
            uS = blendNoise(seed + 75, wx, wz);
            uB = blendNoise(seed + 76, wx, wz);
        }
        double cont = r.bilinear(r.cont, u, v, -1.5f);
        double relief = r.bilinear(r.relief, u, v, 0f) / ys;
        // River and lake water gets the river biome (and with it salmon and squid),
        // but only from RiverRasterizer.BIOME_INSET (3) blocks inside the water:
        // biomes are decided on a 4-block grid and blended about 2 blocks either
        // way, so the margin OUTSIDE the water used before spread the river biome,
        // and its grass and dirt, over the banks (dirt banks along desert rivers).
        // Now the land biome reaches a little onto the water instead; streams
        // narrower than about 7 blocks keep the land biome (their fish come from
        // dev.resonic.world.RiverSpawns).
        // Not where the water surface is above RIVER_BIOME_MAX_ABOVE_SEA: see there.
        int wl = r.rasterizer.innerWaterLevel(wx, wz, base >= 0, base >= 2);
        boolean water = wl != core.rivers.SealPass.NONE && wl <= RIVER_BIOME_MAX_ABOVE_SEA;
        boolean sea = base < 0 && !water;
        // Nor along a lake's edge where its floor is under the sea's level (crater lakes,
        // enclosed seas): within BIOME_INSET of the shore the lake is not "water" above,
        // and a ring of ocean biome ran round the lake there.
        if (sea && r.bilinear(r.cont, u, v, -1.5f) > 0 && r.rasterizer.waterLevelInside(wx, wz, true, true, 0) != core.rivers.SealPass.NONE) sea = false;

        ClimateSample c = new ClimateSample();
        c.coreHumid = humid;
        c.coreCont = cont;
        c.surfaceY = settings.seaLevel - 1 + base;
        c.gx = gx;
        c.gz = gz;
        c.cell = r.cell;
        c.land = !sea;

        c.temperature = tempParam(seaTemp, elev);
        final double tempRaw = c.temperature;               // before the blend (pale garden margin, below)
        if (nb != null) {
            // Slope of the sea-level part only: altitude cooling is not blended.
            double gT = slope(tempParam(nb[0][0], elev), tempParam(nb[1][0], elev),
                              tempParam(nb[2][0], elev), tempParam(nb[3][0], elev));
            c.temperature = blendFlip(c.temperature, gT, TEMP_LIMITS, blend, uT);
        }
        // Active volcanoes are warm (the user, 2026-12-03: "no snow on top of active
        // volcanoes"); applied below, once the kind of land is known.
        double heat = volcanoHeat(wx, wz);
        // Biomes see the climate's humidity plus patches (biomePatches): rain
        // falls by distance from the sea, which left wide inland bands of one
        // middle humidity, i.e. plains and forest. Rivers keep the plain
        // climate humidity (r.humid); so do swamps and the cave biomes below.
        // Which knots turn it into vanilla's bins is decided with the land's
        // kind, below (ordinary land in cool and temperate climates has its own).
        double biomeHumid = humid + patches;
        // Big rivers bring moisture to the land beside them (RiverNetwork.
        // moistureAt: by their size, along the river's real course, in blobs
        // that cover more of the land closer to the water, up to 60 % of it
        // at the bank, none at the reach, which grows with the cover: up to
        // 60 blocks): more humidity, and hot land cooled towards the warm
        // band, so a desert along a big river can turn into savanna, forest
        // or jungle.
        double mblob = Noise.clamp(0.5 + 0.75 * Noise.fbm(seed + 66, wx / RIVER_BLOB, wz / RIVER_BLOB, 2), 0, 1);
        double moist = r.net.moistureAt(wx - r.netOriginX(), wz - r.netOriginZ(), mblob);
        if (moist > 0) {
            biomeHumid += RIVER_HUMIDITY * moist;
            if (c.temperature > RIVER_COOL_FLOOR) c.temperature = Math.max(RIVER_COOL_FLOOR, c.temperature - RIVER_COOLING * moist);
        }

        // Continentalness. Sea: by depth. Land: by distance from the coast, but
        // the "coast" band (beaches, stony shores) is only for ground within
        // about 2 blocks of sea level, or beaches would be 100 blocks wide.
        if (sea) {
            c.continentalness = pl(elev, SEA_CONT_KNOTS);
            // Deep ocean wherever the water is deep (continentalness under
            // -0.455 from 28 base blocks down, about vanilla's deep oceans).
            // Vanilla's table has no deep warm ocean: hot deep water stayed
            // warm_ocean however deep (the user, 2026-11-27: "as soon as an
            // ocean is deep enough to be considered deep in vanilla minecraft,
            // set its biome to deep ocean"). Deep hot water takes the top of
            // the lukewarm band instead: deep_lukewarm_ocean. Shallow warm
            // ocean (its coral) stays. New worlds only (deepOceans).
            if (settings.deepOceans && c.continentalness < -0.455 && c.temperature >= 0.55) c.temperature = 0.5;
            // The beach biome reaches BEACH_OFFSHORE blocks into the sea: the coast
            // band for shallow water whose distance to the shore (depth divided by
            // the slope of the sea floor) is small. Only shallow water is tested.
            if (-base < BEACH_MAX_DEPTH * ys) {
                double du = 2.0 / r.cell;                    // 2 blocks, in node units
                double gu = (r.smoothHeight(u + du, v) - r.smoothHeight(u - du, v)) / 4.0;
                double gv = (r.smoothHeight(u, v + du) - r.smoothHeight(u, v - du)) / 4.0;
                double slope = Math.max(0.02, Math.sqrt(gu * gu + gv * gv));   // blocks per block
                if (-base / slope <= BEACH_OFFSHORE && (!settings.realShoreBeaches || landWithin(r, u, v, BEACH_OFFSHORE)))
                    c.continentalness = -0.15;
            }
        } else {
            // A caldera's floor is inland, whatever coast ran there before it (Volcanoes.levelOf):
            // low ground in it was the coast band, and a beach.
            double kc = cont < CALDERA_CONT && calderaFloor(wx, wz) ? CALDERA_CONT : cont;
            double k = pl(Math.max(0, kc), LAND_CONT_KNOTS);
            double leftBeach = Noise.smoothstep(2.0, 3.0, elev);
            c.continentalness = Math.max(k, -0.19 + (0.085 * leftBeach));
        }

        // Erosion (what kind of land) and the altitude slice, chosen together.
        //
        // The thresholds come from measuring this generator's terrain (3 seeds):
        //   altitude (base blocks)  share of land  relief: median, 90th percentile
        //        0 ..   9               41 %           3.0     5.5
        //        9 ..  25               34 %           5.8    10.4
        //       25 ..  62               17 %          14.1    20.5
        //       62 .. 105                6 %          20.5    25.5
        //      above 105                 1 %          20.5    37
        // Relief follows altitude closely (hillsides sit at the erosion model's
        // maximum slope, 20.5 per node), so ALTITUDE decides the kind of land
        // and relief only picks out the flattest or steepest part of a zone.
        final double VALLEY = 0.0, LOW = 0.15, MID = 0.33, HIGH = 0.48, PEAKS = 0.66;   // |weirdness| of each slice
        boolean swampy;
        double[] g = null;
        if (nb != null) {
            g = new double[FIELDS];
            for (int f = 0; f < FIELDS; f++) g[f] = slope(nb[0][f], nb[1][f], nb[2][f], nb[3][f]);
            double d = Math.min(Math.min(testDistance(relief, SWAMP_RELIEF, false, g[4]), testDistance(elev, SWAMP_ELEV, false, g[5])),
                                Math.min(testDistance(cont, SWAMP_CONT, true, g[3]), testDistance(humid, SWAMP_HUMID, true, g[2])));
            swampy = blendZone(d, blend, uS);
        } else {
            swampy = relief < SWAMP_RELIEF && elev < SWAMP_ELEV && cont > SWAMP_CONT && humid > SWAMP_HUMID;
        }
        // Only swamps with more swamp round them: lone points and small patches (the blend's blobs past a
        // swamp test's limit, or a tiny zone) came out as mangrove swamp dotted over deserts (the user, 2026-12-06,
        // seed 5542860151736944972 at 6574 -1306: "remove them, only keep mangroove biomes if there are more of it nearby").
        if (swampy) swampy = swampAround(wx, wz);
        // Deltas (Deltas): their land, the low land round them and the shallow
        // water of their front take the delta's biome (below, after the coast).
        int delta = water ? 0 : r.deltaZoneAt(u, v, wx, wz);
        if (delta != 0 && (sea ? elev < -DELTA_WATER_DEPTH : elev > Deltas.ZONE_LAND_MAX)) delta = 0;
        if (!sea && (delta == DeltaScore.RIVER || delta == DeltaScore.TIDE || delta == DeltaScore.MIXED)) swampy = true;
        // Hot climate (the table's hottest band): hills there are badlands, not
        // desert. The table gives badlands for erosion bins 2-3 away from the
        // coast and desert for bin 4, so hot hills are moved to bin 3.
        double rawTemp = seaTemp - altitudeCooling(elev);
        boolean hot = rawTemp >= hotFrom(), dry = humid < 0.30;
        double badlandsD = g != null ? Math.min(testDistance(elevD, BADLANDS_ELEV, true, g[5]), testDistance(relief, BADLANDS_RELIEF, true, g[4])) : 0;
        boolean badlandsGround = hot && !swampy && (g != null
            ? blendZone(badlandsD, blend, uB)
            : elevD > BADLANDS_ELEV && relief > BADLANDS_RELIEF);
        boolean badlandsCore = badlandsGround && (g != null ? badlandsD > 0 : true);   // not a blob the blend pushes out past the zone's edge
        double mag;
        boolean ordinary = false;          // lowlands and hills: vanilla's "middle" biomes (plains, forest ...)
        boolean plateauSlice = false;      // highlands: vanilla's plateau biomes (meadow, cherry grove ...)
        if (water) {                       // ordinary land in the valley slice = river biome
            c.erosion = 0.2;
            mag = VALLEY;
        } else if (sea) {
            c.erosion = 0.2;
            mag = LOW;
        } else if (swampy) {               // bin 6: swamp (temperate) or mangrove (warm)
            c.erosion = 0.75;
            mag = LOW;
        } else if (elevD > 125) {          // bin 0 in the peaks slice: peak biomes
            c.erosion = -0.85;
            mag = PEAKS;
        } else if (elevD > 90) {           // mountain sides: slope biomes (grove, snowy slopes), peaks on the steepest
            // No windswept biomes anywhere (the user, 2026-11-26: "avoid placing
            // windswept biomes at all costs"). They are vanilla's erosion bin 5
            // (0.45 .. 0.55), which this generator only ever chose here and on
            // steep frozen highlands below; every other erosion value it sets
            // stays out of that bin. The steep sides that were windswept
            // (relief WINDSWEPT_RELIEF .. 25) now take the slope biomes of the
            // gentler sides around them, the next biome up the mountain.
            // Rejected: peaks for them (bare stone and ice reaching far down
            // the mountain).
            // Near the coast (continentalness below mid-inland, PEAKS_CONT) the
            // table's bin 0 in this slice is not peaks but the slope biome, grove
            // where humid enough, so the steep band of a mountain side came out
            // as a strip of grove a few blocks wide between the gentler sides'
            // biomes (the user, 2026-12-10, seed 0 at -7753 15260: "there is a
            // thin line of grove here"; asked to take the neighbouring biomes).
            // There the steep sides take the gentler sides' erosion.
            c.erosion = relief > 25 && c.continentalness >= PEAKS_CONT ? -0.85 : -0.55;
            mag = HIGH;
        } else if (elevD > 50) {           // highlands: plateau biomes (meadow, cherry grove ...)
            // Steep frozen highlands were windswept (see above); they now keep
            // the plateau biomes, which where frozen are snowy too (snowy
            // plains, snowy taiga, ice spikes), so the snow cover goes on.
            c.erosion = -0.3;
            mag = HIGH;
            plateauSlice = true;
        } else if (elevD > 25) {           // hills: ordinary biomes (hot: badlands)
            c.erosion = badlandsGround ? -0.1 : pl(relief, HILL_EROSION_KNOTS);
            mag = MID;
            ordinary = true;
        } else {                           // lowlands: ordinary biomes; the roughest tenth reaches bin 3 (hot hills: badlands)
            c.erosion = badlandsGround ? -0.1 : pl(relief, LOW_EROSION_KNOTS);
            mag = LOW;
            ordinary = true;
        }
        // The table's badlands for bin 3 begin mid-inland (continentalness 0.03); nearer the coast
        // (near-inland) it gives the middle biome, desert: badlands ground there came out as desert
        // patches inside the badlands, on the mesas too (the user, 2026-12-08, -7166475823733698507
        // at 1254 583, about 1800 blocks of sand). So badlands ground counts as mid-inland; not the
        // blend's blobs past its edge, which would speckle the deserts near the coast with badlands.
        if (ordinary && badlandsCore && c.continentalness >= -0.11 && c.continentalness < BADLANDS_CONT) c.continentalness = BADLANDS_CONT;
        // Cliff coasts (Coast): the face, a band on top of it and the water at
        // its foot are vanilla's stony shore, which the table gives the coast
        // band of continentalness with rough ground (erosion bins 0-2) in the
        // low and mid slices (the high slice has none, so the low one is used
        // whatever the altitude). Only cliffs at least STONY_MIN base blocks
        // high. At the foot: rock that rises from the water is stony too, a
        // beach (ground within BEACH_TOP base blocks of the sea) stays a
        // beach. Rivers keep their biome.
        if (!water && r.coast != null) {
            // Inland: the face and STONY_TOP behind it, or as far as the regional
            // reach (up to 40-50 blocks); out at sea: STONY_SEA past the foot, or
            // the regional reach (16-24 blocks), whichever is further.
            double[] cl = new double[8];
            if (r.coast.onStack(u, v)) {                  // sea stacks and the rock round their feet
                c.continentalness = STONY_CONTINENTALNESS;
                c.erosion = STONY_EROSION;
                mag = LOW;
                ordinary = false;
            } else if (r.coast.info(u, v, cl) && cl[0] * cl[4] >= Coast.STONY_MIN * ys
                    && (cl[1] <= cl[2] + Coast.STONY_TOP * r.cell || cl[5] <= cl[6])
                    && (sea ? cl[1] >= cl[2] - cl[3] - Math.max(Coast.STONY_SEA * r.cell, cl[7])
                            : cl[1] >= cl[2] - cl[3] - 1.0 || elev >= BEACH_TOP)) {
                c.continentalness = STONY_CONTINENTALNESS;
                c.erosion = STONY_EROSION;
                mag = LOW;
                ordinary = false;
            }
        }
        // Swampy delta zones lie within a block or so of the sea, in the coast
        // band, where the table has beaches, not swamps: lifted just into near
        // inland (vanilla's swamps and mangroves are there), with the swamp
        // erosion bin; on the shallow water of the front too, so the ocean
        // biome starts past it (the user: "push the ocean biome further"; and
        // seed 0 at 2501 -584, swamp, then beach on the water between two
        // lobes, then swamp again).
        // A blend, not one heavy biome (the user: deltas "majorly one heavy
        // biome like mangrove swamps or swamps ... put like, 20% biome and 80%
        // rivers"): swamp (mangrove where warm) in patches over about
        // DELTA_SWAMP_SHARE of the land (blobs about DELTA_SWAMP_BLOB blocks
        // across), the rest of the land and the shallow water the river biome.
        if (delta == DeltaScore.RIVER || delta == DeltaScore.TIDE || delta == DeltaScore.MIXED) {
            c.continentalness = Math.max(c.continentalness, 0.0);
            double patch = Noise.clamp(0.5 + 0.75 * Noise.fbm(seed + 79, wx / DELTA_SWAMP_BLOB, wz / DELTA_SWAMP_BLOB, 2), 0, 1);
            if (!sea && patch < DELTA_SWAMP_CUT) {
                c.erosion = 0.75;                      // swamp bin
                mag = LOW;
            } else {
                c.erosion = 0.2;                       // the river biome, as river water gets it
                mag = VALLEY;
            }
            ordinary = false;
        }
        if (delta == DeltaScore.WAVE) {                // beach: the coast band, an ordinary erosion bin
            c.continentalness = -0.15;
            c.erosion = 0.2;
            mag = LOW;
            ordinary = false;
        }
        // Mushroom islands (RegionLayout.mushroomIslands): land on them and the
        // shallow water round them take vanilla's mushroom fields, which its
        // table gives every continentalness below -1.05; rivers keep theirs.
        if (!water && r.bilinear(r.mushroom, u, v, 0f) > MUSH_MASK && (!sea || elev > -MUSH_SHALLOW * ys)) {
            c.continentalness = MUSH_CONTINENTALNESS;
            ordinary = false;
        }
        // Hot mountains stay badlands to their tops (the user, 2026-12-20: "badlands dont need to be
        // turned into stone peaks"): land hot at the sea's level whose peaks the altitude cooled into
        // the warm band, where the table's peak biome is stony peaks, keeps the hot band there (its
        // peak biome: badlands). Not on volcanoes (their own warmth, below).
        if (heat <= 0 && !water && !sea && !ordinary && c.erosion <= -0.78 && seaTemp >= hotFrom()
                && c.temperature >= TEMP_LIMITS[2] && c.temperature <= TEMP_LIMITS[3]) c.temperature = TEMP_LIMITS[3] + 0.01;
        // Active volcanoes' warmth, only as much as keeps snowy biomes off the cone (the
        // user, 2026-12-07: "a jungle volcano appears in the middle of a taiga biome";
        // every cone used to be warmed into the warm band). Ordinary land (lowland and
        // hills) is snowy only in the frozen band, so it is lifted just into the cool
        // one (VOLCANO_WARM_LOW: snowy taiga turns taiga, taiga stays taiga). Peaks and
        // slopes are snowy up to the temperate band, so they still go to the warm one
        // (VOLCANO_WARM: stony peaks, and the plateau biomes), with the humidity held
        // to the middle bins below so they are forest, never jungle or savanna.
        final boolean volcanoWarm = heat > 0 && !ordinary;
        if (heat > 0) {
            double warm = ordinary ? VOLCANO_WARM_LOW : VOLCANO_WARM;
            if (c.temperature < warm) c.temperature += (warm - c.temperature) * heat;
            // The upper cone of an active stratovolcano: vanilla's peaks (lowest erosion bin, inland, out of
            // the valley slice), which the warm band makes stony peaks.
            if (!water && activeSummit(wx, wz)) {
                c.erosion = Math.min(c.erosion, SUMMIT_EROSION);
                c.continentalness = Math.max(c.continentalness, BADLANDS_CONT);
                if (Math.abs(c.weirdness) < SUMMIT_WEIRD) c.weirdness = c.weirdness < 0 ? -SUMMIT_WEIRD : SUMMIT_WEIRD;
                c.temperature = Math.max(c.temperature, VOLCANO_WARM);
            }
        }
        // No swamps in cold climates (the user, 2026-12-19, seed -9076890524477557318 at
        // -5059 7821: swamp patches on a cold delta): vanilla gives its swamp bin swamps
        // from the cool band up, so below the temperate band the swamp bin becomes ordinary
        // lowland (taiga, snowy taiga ... by humidity).
        if (!water && !sea && mag == LOW && c.erosion >= 0.55 && c.temperature < TEMP_LIMITS[1]) {
            c.erosion = 0.2;
            ordinary = true;
        }
        double[] knots = HUMID_KNOTS;
        if (ordinary && c.temperature >= -0.45 && c.temperature < -0.15) knots = HUMID_KNOTS_COOL;
        else if (ordinary && c.temperature >= -0.15 && c.temperature < 0.2) knots = HUMID_KNOTS_TEMPERATE;
        c.humidity = pl(biomeHumid, knots);
        // Frozen land: river moisture never lifts the humidity into the
        // soaked bin (the user, 2026-11-26: rivers turned snowy taiga into
        // taiga in an ugly pattern). Vanilla's frozen row ends ... snowy taiga,
        // TAIGA: its wettest bin is the green, unsnowy taiga. So where the land
        // itself (without the river) is below that bin, the river can bring
        // it up to just under it, no further; land soaked on its own keeps its
        // taiga. Only the frozen band: warmer climates are untouched.
        // Rejected: cooling the land by rivers (the user's other option),
        // since a lower temperature also changes which cold biomes a place
        // gets, and the soaked bin is the only step that loses the snow.
        if (moist > 0 && c.temperature < FROZEN_TEMPERATURE) {
            double soaked = HUMID_LIMITS[3];
            double without = pl(biomeHumid - RIVER_HUMIDITY * moist, knots);
            if (without < soaked && c.humidity >= soaked) c.humidity = soaked - 0.02;
        }
        final double humRaw = c.humidity;                   // before the blend (pale garden margin, below)
        if (nb != null) {
            double gH = slope(pl(nb[0][1], knots), pl(nb[1][1], knots), pl(nb[2][1], knots), pl(nb[3][1], knots));
            c.humidity = blendFlip(c.humidity, gH, HUMID_LIMITS, blend, uH);
        }
        if (volcanoWarm && c.temperature >= TEMP_LIMITS[2] && c.temperature < TEMP_LIMITS[3])
            c.humidity = Math.max(HUMID_LIMITS[1] + 0.02, Math.min(HUMID_LIMITS[3] - 0.02, c.humidity));

        // Sign of weirdness = normal or variant biome. The choice is constant
        // over patches about 900 blocks across.
        double warp = 0.3 * Noise.simplex(seed + 63, gx / 40.0, gz / 40.0);
        long[] cells = new long[2];
        // Hot and dry with biomesV2: patches twice as wide (eroded badlands
        // "about twice as big", the user, 2026-11-26), from their own cells.
        double cellSize = settings.biomesV2 && hot && dry ? 112.0 : 56.0;
        double border = Noise.cellPair(seed + 64, gx / cellSize + warp, gz / cellSize - warp, cells);
        // Hot and dry: the variant there is eroded badlands (desert has none),
        // so it is chosen for more patches to make large eroded badlands common.
        int share = hot && dry ? 6 : 3;
        // Rare variants made commoner (biomesV2; the user, 2026-12-05, from /resonic borderstats
        // at 2600: "we should have more sparse jungles ..., bamboo jungles and cherry groves
        // definitely"; they came to 0.38, 0.24 and 0.72 % of the area): in the jungle band
        // (vanilla's temperature bin 3, humidity bins 3-4, ordinary land) JUNGLE_VARIANTS of 10
        // patches are the variant (sparse jungle, bamboo jungle); on highlands where the plateau
        // table has cherry groves (cool, driest bin; temperate, two driest) CHERRY_VARIANTS.
        boolean jungleBand = settings.biomesV2 && ordinary && c.temperature >= TEMP_LIMITS[2] && c.temperature < TEMP_LIMITS[3] && c.humidity >= HUMID_LIMITS[2];
        if (jungleBand) share = JUNGLE_VARIANTS;
        if (settings.biomesV2 && plateauSlice && ((c.temperature >= TEMP_LIMITS[0] && c.temperature < TEMP_LIMITS[1] && c.humidity < HUMID_LIMITS[0])
                || (c.temperature >= TEMP_LIMITS[1] && c.temperature < TEMP_LIMITS[2] && c.humidity < HUMID_LIMITS[1]))) share = CHERRY_VARIANTS;
        boolean isVariant = ((cells[0] >>> 8) & 0x7FFFFFFF) % 10 < share;
        // Biome blend of the patches (see the top): near the border with a patch
        // of the other kind, blobs take that patch's choice. Distance: cell
        // units to blocks (the warp is slow enough to leave out).
        if (nb != null && (((cells[1] >>> 8) & 0x7FFFFFFF) % 10 < share) != isVariant) {
            double cover = blendCover(border * cellSize * r.cell, blend);
            if ((isVariant ? uV : 1 - uV) < cover) isVariant = !isVariant;
        }
        // A jungle's dry edge is sparse jungle, a fringe where it gives way to forest or
        // savanna (the same request: "more sparse jungles (perhaps at regions borders)").
        if (jungleBand && c.humidity < HUMID_LIMITS[2] + SPARSE_FRINGE) isVariant = true;
        // No small pale gardens (biomesV2; the user, 2026-11-26: "stop
        // yourself from spawning small amounts of pale garden, restrict it to
        // about only pale gardens with >10k m area"). Pale garden is the
        // variant of temperate, soaked ordinary land; where all three overlap
        // only a little (a corner of a variant patch reaching a soaked bit, a
        // blend blob) it came out in scraps. Here a point only stays pale
        // garden if its own, unblended climate is at least PALE_MARGIN blocks
        // inside the temperate band, the soaked bin and its variant patch
        // (value gap over slope per block, as the biome blend measures
        // distance); otherwise it becomes the plain variant, dark forest. A
        // patch has to be about 2 x PALE_MARGIN across to keep any of it,
        // so smaller ones go (about 40,000 m2 now); large gardens lose a
        // PALE_MARGIN rim to dark forest, which grows round them anyway.
        // Rejected: measuring each patch's area (needs a flood fill over
        // other chunks, which would make the biomes depend on load order).
        //
        // The humidity counted is the land's own, without the moisture of
        // rivers and lakes (the user, 3122540735919555912 at 950 3775: a lake
        // ringed by single pale oaks). Moisture comes in blobs a few blocks
        // across (RIVER_BLOB), and the slope above, measured on the fields
        // without it, could not see their edges, so each blob that reached
        // the soaked bin became a 4-block pale garden, i.e. one tree.
        double humLand = pl(biomeHumid - RIVER_HUMIDITY * moist, knots);
        if (settings.biomesV2 && isVariant && humRaw >= HUMID_LIMITS[3] && humLand < HUMID_LIMITS[3]
                && tempRaw >= TEMP_LIMITS[1] && tempRaw < TEMP_LIMITS[2]) {
            isVariant = false;                               // soaked only by the river: dark forest
        }
        if (settings.biomesV2 && isVariant && humLand >= HUMID_LIMITS[3] && tempRaw >= TEMP_LIMITS[1] && tempRaw < TEMP_LIMITS[2]) {
            double[][] q = nb;
            if (q == null) {
                q = new double[4][FIELDS];
                climateFields(wx + BLEND_STEP, wz, q[0]);
                climateFields(wx - BLEND_STEP, wz, q[1]);
                climateFields(wx, wz + BLEND_STEP, q[2]);
                climateFields(wx, wz - BLEND_STEP, q[3]);
            }
            double margin = border * cellSize * r.cell;
            double gT = slope(tempParam(q[0][0], elev), tempParam(q[1][0], elev),
                              tempParam(q[2][0], elev), tempParam(q[3][0], elev));
            double gH = slope(pl(q[0][1], knots), pl(q[1][1], knots), pl(q[2][1], knots), pl(q[3][1], knots));
            if (gT > 1e-9) margin = Math.min(margin, Math.min(tempRaw - TEMP_LIMITS[1], TEMP_LIMITS[2] - tempRaw) / gT);
            if (gH > 1e-9) margin = Math.min(margin, (humLand - HUMID_LIMITS[3]) / gH);
            if (margin < PALE_MARGIN) isVariant = false;
        }
        // Wet temperate highlands are pale garden too, in vanilla's plateau row, whatever the
        // variant patch; most of the pale garden came from there (the user, 2026-12-07: 0.57 %
        // of the land against vanilla's 0.24; PaleBins, scratch tool, 20 seeds: about 4 of 5
        // pale samples on highlands). The same rule as above, PLATEAU_PALE_MARGIN blocks inside
        // the temperate band and the soaked bin, else just under the soaked bin: meadow.
        if (settings.biomesV2 && plateauSlice && c.humidity >= HUMID_LIMITS[3] && c.temperature >= TEMP_LIMITS[1] && c.temperature < TEMP_LIMITS[2]) {
            double margin = Double.MAX_VALUE;
            if (humLand < HUMID_LIMITS[3]) margin = 0;
            else {
                double[][] q = nb;
                if (q == null) {
                    q = new double[4][FIELDS];
                    climateFields(wx + BLEND_STEP, wz, q[0]);
                    climateFields(wx - BLEND_STEP, wz, q[1]);
                    climateFields(wx, wz + BLEND_STEP, q[2]);
                    climateFields(wx, wz - BLEND_STEP, q[3]);
                }
                double gT = slope(tempParam(q[0][0], elev), tempParam(q[1][0], elev),
                                  tempParam(q[2][0], elev), tempParam(q[3][0], elev));
                double gH = slope(pl(q[0][1], knots), pl(q[1][1], knots), pl(q[2][1], knots), pl(q[3][1], knots));
                if (gT > 1e-9) margin = Math.min(margin, Math.min(tempRaw - TEMP_LIMITS[1], TEMP_LIMITS[2] - tempRaw) / gT);
                if (gH > 1e-9) margin = Math.min(margin, (humLand - HUMID_LIMITS[3]) / gH);
            }
            if (margin < PLATEAU_PALE_MARGIN) c.humidity = HUMID_LIMITS[3] - 0.02;
        }
        c.weirdness = isVariant ? mag : -mag;
        // Under an ice sheet (Glaciers.sheets: the landmass's steady climate under SHEET_LINE) the land
        // is snowy plains and the sea, out under its shelves, frozen ocean (the user, 2026-12-12: "a
        // continental glacier should have the biome: snowny plains or ... ocean", then: "dont use cold
        // oceans for ice sheets, use frozen oceans"; its dome had the biomes of the mountains it stood
        // as high as).
        if (!water && underSheet(r, wx, wz, sea)) {
            if (sea) c.temperature = SHEET_SEA_TEMP;
            else {
                c.temperature = SHEET_LAND_TEMP;
                c.humidity = SHEET_LAND_HUMID;
                c.continentalness = Math.max(c.continentalness, SHEET_LAND_CONT);
                c.erosion = 0.2;
                c.weirdness = -0.15;
            }
        }
        return c;
    }

    /** Ice sheet biomes: vanilla's frozen band, its second humidity bin and ordinary inland lowland (snowy plains, never ice spikes); the sea in the frozen band too (frozen and deep frozen ocean). */
    static final double SHEET_LAND_TEMP = -0.7, SHEET_LAND_HUMID = -0.22, SHEET_LAND_CONT = 0.03, SHEET_SEA_TEMP = -0.7;

    /** Is (wx, wz) an ice sheet's land (its landmass's steady climate under SHEET_LINE), or for the sea, out under its shelf (ice over the sea, colder than SHELF_LINE)? */
    boolean underSheet(Region r, double wx, double wz, boolean sea) {
        if (!settings.glaciers || r.iceEx == null) return false;
        double gx = GlacierIce.gx(settings, wx) + 0.5, gz = GlacierIce.gz(settings, wz) + 0.5;
        if (!sea) return ClimateModel.steadyTemperature(seed, settings, gx, gz, Glaciers.SHEET_WOBBLE) < Glaciers.SHEET_LINE;
        int u = (int) Math.round(r.toU(wx)), v = (int) Math.round(r.toV(wz));
        if (u < 0 || v < 0 || u >= r.n || v >= r.n) return false;
        return r.iceEx[v * r.n + u] > 0 && ClimateModel.seaLevelTemperature(seed, settings, gx, gz) < Glaciers.SHELF_LINE;
    }

    /*
     * Underground, two parameters are bent so that vanilla's cave biome
     * entries are reached: lush caves want humidity >= 0.7, dripstone caves
     * continentalness >= 0.8 (both at depth 0.2 .. 0.9). On the surface those
     * values are rare, so without this there would be almost no cave biomes.
     * Deep dark needs no help: it wants low erosion far below the surface,
     * which is exactly "deep under mountains".
     */

    /** Humidity parameter at height y of the column the sample was taken for. */
    public double humidityAt(ClimateSample c, int y) {
        // Not under hot land (deserts, badlands): lush caves put azalea trees on the
        // surface over them (the user, 2026-12-07: "lots of azalea trees poping up in the
        // desert"). Vanilla's deserts take every humidity, so it has them there too, but
        // rarely; here the bend above made them common.
        if (c.land && c.surfaceY - y >= 24 && c.coreHumid > 0.5 && c.temperature < TEMP_LIMITS[3] && caveNoise(c, y) > 0.25) return Math.max(c.humidity, 0.8);
        return c.humidity;
    }

    /** Continentalness parameter at height y of the column the sample was taken for. */
    public double continentalnessAt(ClimateSample c, int y) {
        if (c.land && c.surfaceY - y >= 24 && c.coreCont > 0.3 && caveNoise(c, y) < -0.4) return Math.max(c.continentalness, 0.9);
        return c.continentalness;
    }

    private double caveNoise(ClimateSample c, int y) {
        return Noise.fbm(seed + 71, c.gx / 14.0, c.gz / 14.0 + y / (14.0 * c.cell), 2);
    }
}
