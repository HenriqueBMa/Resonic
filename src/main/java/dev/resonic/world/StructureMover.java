package dev.resonic.world;

import core.terrain.WorldModel;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.StructureType;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/**
 * Structures that land in a river are moved aside (the user, 2026-11-19:
 * "if a structure falls right into a river, try moving it aside (can be even
 * 100 meters away), if not possible, leave it there").
 *
 * How: vanilla picks a chunk for each structure (its placement: spacing,
 * salt, exclusion zones) and then builds it there (Structure.generate, from
 * the chunk's position: height, biome check, layout). When the built
 * structure stands in river or lake water, it is built again as if its chunk
 * were a nearby one, nearest first, up to MAX_SHIFT blocks away, and the
 * first that is dry is kept. Built anew, not shifted: the new spot gets its
 * own ground height, its own biome check (a village cannot move into a
 * desert or onto the river biome) and its own layout. If no spot works, the
 * original is kept.
 *
 * The start is still stored in the chunk vanilla chose (only that chunk can
 * be written to at this stage). Minecraft finds a structure's pieces through
 * that chunk, from up to 8 chunks away (ChunkGenerator.createReferences),
 * so a moved structure must still fit within 8 chunks of it; for villages
 * (pieces up to 80 blocks from the centre) that leaves room to move about 30
 * blocks, for temples and huts the full 100.
 *
 * What counts as "in the river": a solid piece with at least WET_SHARE of its
 * footprint 1+ block inside river or lake water (WorldModel.inlandWaterAt,
 * every 2 blocks). Village streets (terrain-following pieces) are left out:
 * vanilla bridges water on them with planks.
 *
 * Only surface structures; and not the ones made for water (monuments,
 * shipwrecks, ocean ruins, swamp huts on their stilts). Underground ones
 * (strongholds, mineshafts, ancient cities, trial chambers) are never moved;
 * trail ruins, buried just under the ground, are (isBuried, since
 * 2026-11-20), whenever water or a grotto comes within BURIED_MARGIN of
 * them.
 *
 * Known side effects: /locate and explorer maps point at the moved spot
 * until the chunk is saved and loaded again, then at the stored chunk (at
 * most MAX_SHIFT blocks off). A moved structure can come closer to another
 * one than vanilla's spacing allows (by up to MAX_SHIFT).
 * Rejected: shifting the built pieces sideways (their heights were taken at
 * the old spot, so houses would float or sink), and moving the start into
 * another chunk (not writable while structures are placed).
 */
public final class StructureMover {
    private StructureMover() {}

    /** Farthest a structure is moved (blocks). */
    static final int MAX_SHIFT = 100;
    /** Most rebuilds tried per structure (each a full Structure.generate). */
    static final int MAX_TRIES = 48;
    /** Share of a solid piece's footprint in water that makes it "in the river". */
    static final double WET_SHARE = 0.2;
    /**
     * Villages (with bridges) count water only this far in from its edge
     * (blocks): rivers up to about 15 blocks wide do not move them (3 at
     * first, about 6; the user: "let villages spawn near rivers up to 10
     * blocks wide", with a bridge over them; then 5, 10 wide; then, the user,
     * 2026-11-27, "let villages spawn near bigger rivers ... bridges up to
     * 15m wide are fine"). The village's own layout keeps its pieces out of
     * the water (VillageJigsaw); this only stops sites right over a river.
     */
    static final double VILLAGE_CREEK_MARGIN = 7.5;
    /** How far from its stored chunk a structure may reach (chunks), see the class comment. */
    static final int REFERENCE_RADIUS = 8;

    /** Chunk offsets within MAX_SHIFT, nearest first (not 0, 0). */
    private static final int[][] OFFSETS;
    static {
        List<int[]> l = new ArrayList<>();
        int r = (MAX_SHIFT + 15) / 16;
        for (int dz = -r; dz <= r; dz++) for (int dx = -r; dx <= r; dx++) {
            if ((dx != 0 || dz != 0) && dx * dx + dz * dz <= (MAX_SHIFT / 16.0) * (MAX_SHIFT / 16.0)) l.add(new int[] {dx, dz});
        }
        l.sort((a, b) -> Integer.compare(a[0] * a[0] + a[1] * a[1], b[0] * b[0] + b[1] * b[1]));
        OFFSETS = l.toArray(new int[0][]);
    }

    /** Counters for the self-check: surface structures checked, found in water, moved, left. */
    public static final java.util.concurrent.atomic.AtomicInteger CHECKED = new java.util.concurrent.atomic.AtomicInteger(), WET = new java.util.concurrent.atomic.AtomicInteger(),
        MOVED = new java.util.concurrent.atomic.AtomicInteger(), LEFT = new java.util.concurrent.atomic.AtomicInteger();

    /** Structure.generate, moved out of rivers where needed (called from ChunkGeneratorMixin). */
    public static StructureStart generate(Structure structure, Holder<Structure> holder, ResourceKey<Level> dimension, RegistryAccess registries,
                                          ChunkGenerator generator, BiomeSource biomes, RandomState randomState, StructureTemplateManager templates,
                                          long seed, ChunkPos chunkPos, int references, LevelHeightAccessor height, Predicate<Holder<Biome>> validBiome) {
        // (Villages' buildings in the water were left out, then moved, here,
        // after the jigsaw had laid them; now the jigsaw never lays them
        // there: VillageJigsaw.)
        return generateMoved(structure, holder, dimension, registries, generator, biomes, randomState, templates, seed, chunkPos,
            references, height, validBiome);
    }

    private static StructureStart generateMoved(Structure structure, Holder<Structure> holder, ResourceKey<Level> dimension, RegistryAccess registries,
                                          ChunkGenerator generator, BiomeSource biomes, RandomState randomState, StructureTemplateManager templates,
                                          long seed, ChunkPos chunkPos, int references, LevelHeightAccessor height, Predicate<Holder<Biome>> validBiome) {
        WorldModel model = ResonicChunkGenerator.modelOf(randomState);
        String n = name(holder);
        boolean village = n.startsWith("village");
        // A village whose site VillageSites chose in a kindred biome (a plains
        // village in a forest, ...) may stand in it there.
        if (village && model != null && VillageSites.extraSite(model, chunkPos)) {
            Predicate<Holder<Biome>> own = validBiome;
            validBiome = b -> own.test(b) || VillageSites.extraBiome(n, b);
        }
        // Biomes a village may stand in as freely as its own (VillageSites.alsoNative:
        // taiga villages in old-growth taiga).
        if (village && model != null && model.settings.oldGrowthTaigaVillages) {
            Predicate<Holder<Biome>> own = validBiome;
            WorldModel m = model;
            validBiome = b -> own.test(b) || VillageSites.alsoNative(m, n, b);
        }
        StructureStart start = structure.generate(holder, dimension, registries, generator, biomes, randomState, templates, seed, chunkPos, references, height, validBiome);
        boolean buried = isBuried(holder);
        // A trial chamber a meteorite's crater cut into is left out (the user, 2026-12-07:
        // "if a trial chamber gets exposded by a meteor, remove it").
        if (start.isValid() && model != null && n.equals("trial_chambers") && openedByCrater(model, start)) {
            if (LOG) dev.resonic.Resonic.LOGGER.info("Resonic: trial chambers at {} {} opened by an impact crater, left out",
                start.getBoundingBox().getCenter().getX(), start.getBoundingBox().getCenter().getZ());
            return StructureStart.INVALID_START;
        }
        if (!start.isValid() || !(buried || movable(structure))) return start;
        if (model == null) return start;
        // No village on an active volcano (the user, 2026-12-03): its lava, its
        // crater; moving it a few dozen blocks would not get it off the mountain.
        if (village && model.onActiveVolcano(start.getBoundingBox().getCenter().getX(), start.getBoundingBox().getCenter().getZ())) {
            if (LOG) dev.resonic.Resonic.LOGGER.info("Resonic: {} at {} {} is on an active volcano, left out", n, start.getBoundingBox().getCenter().getX(), start.getBoundingBox().getCenter().getZ());
            return StructureStart.INVALID_START;
        }
        CHECKED.incrementAndGet();
        // Villages count only water VILLAGE_CREEK_MARGIN in from its edge: a
        // creek narrower than twice that no longer moves them, their streets
        // get bridges over it (VillageBridges; the user, 2026-11-27: "you can
        // now not avoid creeks as bad").
        double margin = village && model.settings.villageBridges ? VILLAGE_CREEK_MARGIN : 1.0;
        if (!(buried ? nearWater(model, start) : inWater(model, start, margin, !village)) && !nearLava(model, start)) return start;
        WET.incrementAndGet();
        BoundingBox old = start.getBoundingBox();
        int lo = (chunkPos.x - REFERENCE_RADIUS) << 4, hiX = ((chunkPos.x + REFERENCE_RADIUS) << 4) + 15;
        int loZ = (chunkPos.z - REFERENCE_RADIUS) << 4, hiZ = ((chunkPos.z + REFERENCE_RADIUS) << 4) + 15;
        int tries = 0;
        for (int[] o : OFFSETS) {
            int sx = o[0] << 4, sz = o[1] << 4;
            // Cheap first test: the old layout moved by the same amount must fit
            // (a rebuilt layout is about as large; checked properly below).
            if (old.minX() + sx < lo || old.maxX() + sx > hiX || old.minZ() + sz < loZ || old.maxZ() + sz > hiZ) continue;
            if (++tries > MAX_TRIES) break;
            ChunkPos at = new ChunkPos(chunkPos.x + o[0], chunkPos.z + o[1]);
            StructureStart moved = structure.generate(holder, dimension, registries, generator, biomes, randomState, templates, seed, at, references, height, validBiome);
            if (!moved.isValid()) continue;
            BoundingBox b = moved.getBoundingBox();
            if (b.minX() < lo || b.maxX() > hiX || b.minZ() < loZ || b.maxZ() > hiZ) continue;
            if (buried ? nearWater(model, moved) : inWater(model, moved, margin, !village)) continue;
            if (nearLava(model, moved)) continue;
            MOVED.incrementAndGet();
            if (LOG) dev.resonic.Resonic.LOGGER.info("Resonic: {} at {} {} was in a river, moved {} blocks (try {})",
                name(holder), old.getCenter().getX(), old.getCenter().getZ(), Math.round(16 * Math.hypot(o[0], o[1])), tries);
            return moved;
        }
        LEFT.incrementAndGet();
        if (LOG) dev.resonic.Resonic.LOGGER.info("Resonic: {} at {} {} is in a river, no dry spot found ({} tries){}",
            name(holder), old.getCenter().getX(), old.getCenter().getZ(), Math.min(tries, MAX_TRIES), buried ? ", left out" : "");
        // A buried ruin with no clear spot is left out: opened by a river or a
        // fall it looked worse than none (seed 0 at 272 -862, 48 tries round a
        // cascade among many rivers).
        return buried ? StructureStart.INVALID_START : start;
    }

    /** Each move is logged during self-checks only (-Dresonic.selfcheck). */
    private static final boolean LOG = System.getProperty("resonic.selfcheck") != null;

    private static String name(Holder<Structure> h) {
        return h.unwrapKey().map(k -> k.identifier().getPath()).orElse("?");
    }

    private static boolean movable(Structure s) {
        if (s.step() != GenerationStep.Decoration.SURFACE_STRUCTURES) return false;
        StructureType<?> t = s.type();
        return t != StructureType.OCEAN_MONUMENT && t != StructureType.SHIPWRECK && t != StructureType.OCEAN_RUIN && t != StructureType.SWAMP_HUT;
    }

    /**
     * Buried structures moved like surface ones (the user, 2026-11-20: a
     * waterfall "falls into a trail ruin"): trail ruins lie just under the
     * ground, and a river, a fall's pool or a grotto cut into them opens them
     * up. Any column of theirs within BURIED_MARGIN blocks of river or lake
     * water, or with a grotto, counts (nearWater).
     */
    private static boolean isBuried(Holder<Structure> h) {
        String n = name(h);
        // Ruined portals too (not the ocean ones, made for water): their
        // netherrack spreads over their whole area at the ground's level, and
        // a portal passing the solid-piece test (under WET_SHARE in water)
        // still laid netherrack across the river beside it (the user, seed
        // 2026 at 373 100 -624). Strict like trail ruins; none if no spot is clear.
        return n.equals("trail_ruins") || (n.startsWith("ruined_portal") && !n.equals("ruined_portal_ocean"));
    }

    static final int BURIED_MARGIN = 3;

    /** A piece with less than this much ground over it (blocks, crater floor or lake bed to the piece's top) is open. */
    static final int CRATER_COVER = 4;

    /**
     * True if an impact crater (WorldModel.impactsNear, out to its rim) reaches
     * the structure and its ground comes down to within CRATER_COVER of any
     * piece's top there (every 2 blocks over the piece and CRATER_COVER round
     * it): the crater, or its lake, opens the piece.
     */
    static boolean openedByCrater(WorldModel model, StructureStart start) {
        if (!model.settings.plateContinents) return false;
        BoundingBox all = start.getBoundingBox();
        java.util.List<double[]> craters = new java.util.ArrayList<>();
        for (int cz = all.minZ() >> 4; cz <= all.maxZ() >> 4; cz += 2) for (int cx = all.minX() >> 4; cx <= all.maxX() >> 4; cx += 2) {
            for (double[] c : model.impactsNear(cx, cz)) {
                boolean seen = false;
                for (double[] o : craters) seen |= o[0] == c[0] && o[1] == c[1];
                if (!seen) craters.add(c);
            }
        }
        if (craters.isEmpty()) return false;
        for (var piece : start.getPieces()) {
            BoundingBox b = piece.getBoundingBox();
            for (int z = b.minZ() - CRATER_COVER; z <= b.maxZ() + CRATER_COVER; z += 2) {
                for (int x = b.minX() - CRATER_COVER; x <= b.maxX() + CRATER_COVER; x += 2) {
                    boolean inCrater = false;
                    for (double[] c : craters) inCrater |= Math.hypot(x + 0.5 - c[0], z + 0.5 - c[1]) <= c[2];
                    if (!inCrater) continue;
                    core.rivers.ColumnPatch p = model.chunk(x >> 4, z >> 4);
                    if (p.groundY[((z & 15) << 4) | (x & 15)] <= b.maxY() + CRATER_COVER) return true;
                }
            }
        }
        return false;
    }

    /** Lava this close to a structure (blocks) moves it like water does: nothing of wood next to it. */
    static final int LAVA_MARGIN = 6;

    /**
     * True if any column of the structure, or within LAVA_MARGIN of it, holds
     * lava (ColumnPatch.lavaY: plate worlds, round active volcanoes,
     * core.terrain.LavaFlows). A village on a lava flow would burn.
     */
    static boolean nearLava(WorldModel model, StructureStart start) {
        if (!model.settings.plateContinents) return false;
        BoundingBox b = start.getBoundingBox();
        for (int z = b.minZ() - LAVA_MARGIN; z <= b.maxZ() + LAVA_MARGIN; z++) {
            for (int x = b.minX() - LAVA_MARGIN; x <= b.maxX() + LAVA_MARGIN; x++) {
                core.rivers.ColumnPatch p = model.chunk(x >> 4, z >> 4);
                if (p.hasLava(((z & 15) << 4) | (x & 15))) return true;
            }
        }
        return false;
    }

    /** True if any column of the structure, or within BURIED_MARGIN of it, holds river or lake water or a grotto. */
    static boolean nearWater(WorldModel model, StructureStart start) {
        BoundingBox b = start.getBoundingBox();
        for (int z = b.minZ() - BURIED_MARGIN; z <= b.maxZ() + BURIED_MARGIN; z++) {
            for (int x = b.minX() - BURIED_MARGIN; x <= b.maxX() + BURIED_MARGIN; x++) {
                core.rivers.ColumnPatch p = model.chunk(x >> 4, z >> 4);
                int i = ((z & 15) << 4) | (x & 15);
                if (p.hasGrotto(i)) return true;
                if (p.hasWater(i) && (p.flags[i] & (core.rivers.ColumnPatch.RIVER | core.rivers.ColumnPatch.LAKE)) != 0) return true;
            }
        }
        return false;
    }

    /**
     * True if a solid piece of the structure has WET_SHARE or more of its footprint in river or lake water;
     * for all but villages (strict), any river or lake water under a solid piece at all (the user, 2026-12-14,
     * seed 2151086512448844511 at 336 -848: "a desert pyramid blocks a creek": a 3-block creek was under 14 %
     * of its 21-block footprint, below WET_SHARE).
     */
    static boolean inWater(WorldModel model, StructureStart start, double margin, boolean strict) {
        for (StructurePiece p : start.getPieces()) {
            if (p instanceof PoolElementStructurePiece pe && pe.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING) continue;
            // A village's bridges stand over water by design: counted, a bridge
            // over a river wider than twice the margin moved its whole village.
            if (p instanceof VillageBridgePiece) continue;
            BoundingBox b = p.getBoundingBox();
            if (strict) {
                for (int z = b.minZ(); z <= b.maxZ(); z++) for (int x = b.minX(); x <= b.maxX(); x++) {
                    core.rivers.ColumnPatch c = model.chunk(x >> 4, z >> 4);
                    int i = ((z & 15) << 4) | (x & 15);
                    if (c.hasWater(i) && (c.flags[i] & (core.rivers.ColumnPatch.RIVER | core.rivers.ColumnPatch.LAKE)) != 0) return true;
                }
                continue;
            }
            int n = 0, wet = 0;
            for (int z = b.minZ(); z <= b.maxZ(); z += 2) for (int x = b.minX(); x <= b.maxX(); x += 2) {
                n++;
                if (model.inlandWaterAt(x, z, margin)) wet++;
            }
            if (n > 0 && wet >= WET_SHARE * n) return true;
        }
        return false;
    }
}
