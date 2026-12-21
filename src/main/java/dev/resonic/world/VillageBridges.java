package dev.resonic.world;

import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;

/**
 * Village streets and rivers (the user, 2026-11-27): "when a river passes a
 * village path, remove it together with the grass blocks it comes with";
 * then "there are still trees and flowers where the village paths passed
 * through", and "further remove all village paths 3 blocks away from the
 * river as well, than make an arched bridge to connect the sides, the plank
 * type must make sense: oak in plains, spruce in taigas".
 *
 * Runs right after a village's pieces are placed in a chunk
 * (StructureStartMixin, StructureStart.placeInChunk), before that chunk's
 * trees and flowers, so none grow on the street's grass over the water.
 * Works only inside the chunk being placed (chunkBox); everything is worked
 * out from the village's pieces and the terrain model, the same from every
 * chunk, so a bridge across a chunk border comes out whole.
 *
 *  1. In every street piece (terrain-matching jigsaw pieces): dirt path,
 *     grass and dirt (and the planks vanilla lays over water) in the water
 *     of a river or lake column give way to the water. All worlds: it is
 *     decoration, no seam with old chunks.
 *  2. New worlds (WorldSettings.villageBridges): dirt path on dry ground
 *     within PATH_CLEAR blocks of river or lake water becomes grass (sand
 *     over sand), and where a street crosses the water an arched bridge
 *     joins its ends (bridge).
 *
 * Rejected: stopping the jigsaw from laying the street at all (vanilla lays
 * it in one pass over the whole piece; the piece would need rebuilding), and
 * a flat bridge (the user asked for an arch; it also keeps boats passing).
 */
public final class VillageBridges {
    private VillageBridges() {}

    /** Path within this many blocks of river or lake water is removed. */
    static final int PATH_CLEAR = 3;
    /** Bridges reach this far past the water on each side (to the path that is left). */
    static final int BRIDGE_REACH = PATH_CLEAR + 1;
    /** Crossings wider than this (blocks of water) get no bridge. */
    static final int BRIDGE_MAX_WATER = 32;
    /** Deck at least this far above the water surface (blocks): one block of air between. */
    static final int CLEARANCE = 2;
    /** Width of a bridge (blocks): a walkway of one block between two rails. */
    static final int BRIDGE_WIDTH = 3;
    // (Spacing rules for bridges, a flat 15 blocks and then "not side by
    // side", gave way to joining the village's parts: plan.)
    /** A piece covering more columns than this is a building a bridge may not run into. */
    static final int HOUSE_MIN_AREA = 9;
    /** Each bridge is logged during self-checks only (-Dresonic.selfcheck). */
    private static final boolean LOG = System.getProperty("resonic.selfcheck") != null;

    /** A bridge along x (axisX) or z: footprint s0..s1 along it, c0..c1 across, deck heights by s. */
    /** A bridge along x (axisX) or z: s0 .. s1 along, c0 .. c1 across, deck heights by s; k = s - s0 from archLo to archHi is the arch, the rest plain path on the ground. */
    private record Bridge(boolean axisX, int s0, int s1, int c0, int c1, int[] deck, String wood, String path, List<BoundingBox> keepOut, int archLo, int archHi,
                          boolean newStyle, int[] pillars, int[] lanterns) {}

    /**
     * Hillside ground out of village buildings, just before the village's
     * pieces are placed in a chunk (StructureStartMixin, placeInChunk HEAD;
     * new worlds, WorldSettings.villageInteriors). Vanilla's village pieces
     * are placed without their air blocks (legacy pool elements skip air), so
     * a room only comes out empty if the ground was not there: vanilla relies
     * on its terrain shaping round structures (the beardifier) to carve the
     * slope away, and its pull is bounded; Resonic's slopes can be steeper,
     * and dirt and grass stayed inside houses (the user, 2026-11-27). Here,
     * in every building (rigid piece bigger than HOUSE_MIN_AREA columns),
     * from its ground level (the piece's bottom + its element's ground level
     * delta, where the room starts) to its top, natural ground and the plants
     * on it become air; the building's own blocks are placed afterwards, so
     * a farm's soil or a pen's grass stays.
     * Rejected: clearing after placing (the piece's own dirt and grass could
     * not be told from the hill's), and a stronger beard for all structures
     * (it shapes terrain for every structure in every chunk near one).
     */
    public static void beforePlace(StructureStart start, WorldGenLevel level, BoundingBox chunkBox) {
        WorldModel model = ResonicChunkGenerator.modelOf(level.getLevel().getChunkSource().randomState());
        if (model == null || !model.settings.villageInteriors || !isVillage(start, level)) return;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int cleared = 0;
        for (StructurePiece sp : start.getPieces()) {
            if (!(sp instanceof PoolElementStructurePiece p) || p.getElement().getProjection() != StructureTemplatePool.Projection.RIGID) continue;
            BoundingBox b = p.getBoundingBox();
            if (b.getXSpan() * b.getZSpan() <= HOUSE_MIN_AREA || !b.intersects(chunkBox)) continue;
            int floor = b.minY() + p.getElement().getGroundLevelDelta();
            int x0 = Math.max(b.minX(), chunkBox.minX()), x1 = Math.min(b.maxX(), chunkBox.maxX());
            int z0 = Math.max(b.minZ(), chunkBox.minZ()), z1 = Math.min(b.maxZ(), chunkBox.maxZ());
            for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) for (int y = floor; y <= b.maxY(); y++) {
                BlockState s = level.getBlockState(pos.set(x, y, z));
                if (s.isAir() || !s.getFluidState().isEmpty()) continue;
                if (naturalGround(s) || s.canBeReplaced()) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                    cleared++;
                }
            }
        }
        if (model.settings.softHouseCuts) cleared += softenCuts(model, start, level, chunkBox, pos);
        if (LOG && cleared > 0) dev.resonic.Resonic.LOGGER.info("Resonic: cleared {} blocks of hillside out of village buildings in chunk {} {}",
            cleared, chunkBox.minX() >> 4, chunkBox.minZ() >> 4);
    }

    /**
     * The hill cut back round a building, not a wall at its edge
     * (WorldSettings.softHouseCuts; the user, 2026-11-28: "some village houses cut
     * into terrain too steeply (lowkey they leave a complete wall on its sides), can
     * you drag that terrain by half so the transition goes 100% 50% 0% instead of
     * 100% 0%"): in the CUT_RINGS rings of columns just outside each building's box,
     * ground standing above the building's floor is cut down to a share of the way
     * between the floor and the hill's own surface (more cut nearer the building) (the terrain model's ground there); natural
     * ground and the plants on it only. Bare dirt left on top becomes grass. Only
     * inside the chunk being placed, from every building of the village, so a ring
     * across a chunk border comes out whole.
     */
    private static int softenCuts(WorldModel model, StructureStart start, WorldGenLevel level, BoundingBox chunkBox, BlockPos.MutableBlockPos pos) {
        int cut = 0;
        List<BoundingBox> houses = new ArrayList<>();
        for (StructurePiece sp : start.getPieces()) {
            if (sp instanceof PoolElementStructurePiece p && p.getElement().getProjection() == StructureTemplatePool.Projection.RIGID) {
                BoundingBox b = p.getBoundingBox();
                if (b.getXSpan() * b.getZSpan() > HOUSE_MIN_AREA) houses.add(b);
            }
        }
        for (StructurePiece sp : start.getPieces()) {
            if (!(sp instanceof PoolElementStructurePiece p) || p.getElement().getProjection() != StructureTemplatePool.Projection.RIGID) continue;
            BoundingBox b = p.getBoundingBox();
            if (b.getXSpan() * b.getZSpan() <= HOUSE_MIN_AREA || !b.inflatedBy(CUT_RINGS).intersects(chunkBox)) continue;
            int floor = b.minY() + p.getElement().getGroundLevelDelta();
            for (int z = b.minZ() - CUT_RINGS; z <= b.maxZ() + CUT_RINGS; z++) for (int x = b.minX() - CUT_RINGS; x <= b.maxX() + CUT_RINGS; x++) {
                // Rings 1 .. CUT_RINGS out from the box (the corner columns by the farther side).
                int d = Math.max(Math.max(b.minX() - x, x - b.maxX()), Math.max(b.minZ() - z, z - b.maxZ()));
                if (d < 1 || x < chunkBox.minX() || x > chunkBox.maxX() || z < chunkBox.minZ() || z > chunkBox.maxZ()) continue;
                if (inAny(x, z, houses)) continue;                              // another building's own ground
                ColumnPatch q = model.chunk(x >> 4, z >> 4);
                int i = q.index(x, z);
                if (wet(q, i)) continue;
                int top = q.groundY[i];
                if (top <= floor) continue;
                int keep = floor + (top - floor) * d / (CUT_RINGS + 1);        // ring d keeps d / (CUT_RINGS + 1) of the hill over the floor
                for (int y = top + 2; y > keep; y--) {
                    BlockState s = level.getBlockState(pos.set(x, y, z));
                    if (s.isAir() || !s.getFluidState().isEmpty()) continue;
                    if (naturalGround(s) || s.canBeReplaced()) { level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2); cut++; }
                }
                if (level.getBlockState(pos.set(x, keep, z)).is(Blocks.DIRT) && level.getBlockState(pos.set(x, keep + 1, z)).isAir())
                    level.setBlock(pos, Blocks.GRASS_BLOCK.defaultBlockState(), 2);
            }
        }
        return cut;
    }

    /**
     * Rings of columns round a building that softenCuts cuts back: 2 (the user, 2026-12-06: "village houses currently
     * adjust surrounding terrain through only 1 bloc, do it through 2"), so 100 % 67 % 33 % 0 %; 1 until then (100 % 50 % 0 %).
     */
    static final int CUT_RINGS = 2;
    /** Ground the terrain is made of (not anything a structure or feature puts there). */
    private static boolean naturalGround(BlockState s) {
        return s.is(net.minecraft.tags.BlockTags.DIRT) || s.is(net.minecraft.tags.BlockTags.BASE_STONE_OVERWORLD)
            || s.is(Blocks.SAND) || s.is(Blocks.RED_SAND) || s.is(Blocks.GRAVEL) || s.is(Blocks.CLAY)
            || s.is(Blocks.SANDSTONE) || s.is(Blocks.RED_SANDSTONE) || s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.POWDER_SNOW)
            || s.is(Blocks.DIRT_PATH) || s.is(Blocks.TERRACOTTA);
    }

    public static void afterPlace(StructureStart start, WorldGenLevel level, BoundingBox chunkBox) {
        WorldModel model = ResonicChunkGenerator.modelOf(level.getLevel().getChunkSource().randomState());
        if (model == null || !isVillage(start, level)) return;
        List<BoundingBox> streets = new ArrayList<>(), others = new ArrayList<>();
        for (StructurePiece p : start.getPieces()) {
            if (p instanceof PoolElementStructurePiece pe && pe.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING) {
                streets.add(p.getBoundingBox());
            } else {
                others.add(p.getBoundingBox());                              // houses, wells, farms, walls, lamps
            }
        }
        if (streets.isEmpty()) return;
        List<BoundingBox> buildings = new ArrayList<>();
        for (BoundingBox o : others) if (o.getXSpan() * o.getZSpan() > HOUSE_MIN_AREA) buildings.add(o);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        boolean v2 = model.settings.villageBridges;
        // ---- 1 and 2: the street's blocks in and near the water
        for (BoundingBox b : streets) {
            int x0 = Math.max(b.minX(), chunkBox.minX()), x1 = Math.min(b.maxX(), chunkBox.maxX());
            int z0 = Math.max(b.minZ(), chunkBox.minZ()), z1 = Math.min(b.maxZ(), chunkBox.maxZ());
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    ColumnPatch p = model.chunk(x >> 4, z >> 4);
                    int i = p.index(x, z);
                    if (wet(p, i)) {
                        for (int y = p.groundY[i] + 1; y <= p.waterY[i] + 1; y++) {
                            BlockState s = level.getBlockState(pos.set(x, y, z));
                            if (s.is(Blocks.DIRT_PATH) || s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.DIRT) || isPlanks(s)) {
                                level.setBlock(pos, y <= p.waterY[i] ? RiverWater.at(p, i, y) : Blocks.AIR.defaultBlockState(), 2);
                            }
                        }
                    }
                    // (Path within PATH_CLEAR blocks of the water was turned to
                    // grass for a while; the user, 2026-11-27: "let there be".)
                }
            }
        }
        // ---- 1b: water buried by the ground vanilla raises round houses
        //      (beard_thin, a few blocks out from each piece): in chunks with a
        //      structure Resonic's own water pass is skipped, so a creek beside
        //      a house was filled with grass (the user, seed 7433182038201517966
        //      at 359 118 -282). Every inland water column of this chunk not
        //      inside a piece other than a street gets its water back, and
        //      natural ground up to 3 blocks over it is cleared.
        for (int z = chunkBox.minZ(); z <= chunkBox.maxZ(); z++) {
            for (int x = chunkBox.minX(); x <= chunkBox.maxX(); x++) {
                ColumnPatch p = model.chunk(x >> 4, z >> 4);
                int i = p.index(x, z);
                if (!wet(p, i) || inAny(x, z, others)) continue;
                for (int y = p.groundY[i] + 1; y <= p.waterY[i] + 3; y++) {
                    BlockState s = level.getBlockState(pos.set(x, y, z));
                    // Ground, and plants left floating over the water once the
                    // street's path under them is gone (a taiga street's ferns).
                    boolean ground = s.is(net.minecraft.tags.BlockTags.DIRT) || s.is(Blocks.DIRT_PATH) || s.is(Blocks.GRAVEL)
                        || s.is(Blocks.SAND) || s.is(Blocks.CLAY) || s.is(Blocks.STONE)
                        || (y > p.waterY[i] && s.canBeReplaced() && s.getFluidState().isEmpty());
                    if (y <= p.waterY[i] ? !(ground || s.isAir()) : !ground) continue;
                    level.setBlock(pos, y <= p.waterY[i] ? RiverWater.at(p, i, y) : Blocks.AIR.defaultBlockState(), 2);
                }
            }
        }
        if (LOG) {                                                              // buildings over water (self-checks), each once
            for (StructurePiece p : start.getPieces()) {
                BoundingBox b = p.getBoundingBox();
                if (p instanceof PoolElementStructurePiece pe && pe.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING) continue;
                if (b.minX() >> 4 != chunkBox.minX() >> 4 || b.minZ() >> 4 != chunkBox.minZ() >> 4) continue;
                if (VillageJigsaw.wetIn(model, b)) dev.resonic.Resonic.LOGGER.info("Resonic: building over water at {} {} .. {} {}: {}",
                    b.minX(), b.minZ(), b.maxX(), b.maxZ(), p instanceof PoolElementStructurePiece pe ? pe.getElement() : p);
            }
        }
        if (LOG) {                                                              // what still stands in the water (self-checks)
            int shown = 0;
            for (int z = chunkBox.minZ(); z <= chunkBox.maxZ() && shown < 6; z++) for (int x = chunkBox.minX(); x <= chunkBox.maxX() && shown < 6; x++) {
                ColumnPatch p = model.chunk(x >> 4, z >> 4);
                int i = p.index(x, z);
                if (!wet(p, i)) continue;
                for (int y = p.groundY[i] + 1; y <= p.waterY[i] + 1; y++) {
                    BlockState s = level.getBlockState(pos.set(x, y, z));
                    if (s.isAir() || s.getFluidState().is(net.minecraft.tags.FluidTags.WATER)) continue;
                    dev.resonic.Resonic.LOGGER.info("Resonic: in the water at {} {} {} (water {}): {}{}", x, y, z, p.waterY[i], s.getBlock(),
                        inAny(x, z, others) ? " (in a piece)" : inAny(x, z, streets) ? " (in a street)" : "");
                    shown++;
                    break;
                }
            }
        }
        // (Bridges are pieces of the village now, laid as it is laid out:
        // VillageJigsaw.tryBridges, VillageBridgePiece, built by build below.)
        if (model.settings.villageInteriors) sealFarmWater(start, level, chunkBox, villageId(start, level).contains("desert"), pos);
        if (model.settings.fewerPathPatches) fillPathPatches(model, streets, level, chunkBox, pos);
        levelPathSteps(model, streets, level, chunkBox);
    }

    /**
     * Single street columns a step off the street round them (the user, 2026-12-14, seed 8317323420296911059:
     * at 1051 84 561 "the village path has 1 block higher than all the paths around it", at 1054 83 563 and
     * 1081 81 591 "a hole surrounded by 4 village paths"; 2026-12-17: "village path blocks with 3 higher path
     * neighbors should be higher, path blocks with 3 shorter path neighbors should be shorter (this applies to
     * grass paths as well), do this as a one way pass, for this consideration paths have only 4 neighbors"):
     * vanilla's street follows the ground column by column, so a one-column bump or pit in the ground showed in
     * it. Every street column (inside a street piece, its top dirt path or a ground block the street mixes in:
     * grass, dirt, sand, gravel, sandstone; streetTop) is looked at once, in order, against the street columns on
     * its 4 sides as they stand then. With 3 or 4 of them higher it comes up to the lowest of those; with 3 or 4
     * lower, down to the highest of those. Its top block moves with it (a pit is filled with dirt under it; a
     * bump's top comes down, a plant on it taken off).
     */
    private static void levelPathSteps(WorldModel model, List<BoundingBox> streets, WorldGenLevel level, BoundingBox chunkBox) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        // One block into the chunks round it too: a pit on a chunk's edge was looked at before the next chunk's
        // street was laid, with no path there to compare (the user, 2026-12-15: "there is still a hole at
        // 1081 81 591", the last row of its chunk).
        int x0 = chunkBox.minX() - 1, x1 = chunkBox.maxX() + 1, z0 = chunkBox.minZ() - 1, z1 = chunkBox.maxZ() + 1;
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
            if (!inAny(x, z, streets)) continue;
            int top = streetTop(model, streets, level, x, z, pos);
            if (top == Integer.MIN_VALUE) continue;
            int up = 0, down = 0, upTo = Integer.MAX_VALUE, downTo = Integer.MIN_VALUE;
            for (Direction d : Direction.Plane.HORIZONTAL) {
                int t = streetTop(model, streets, level, x + d.getStepX(), z + d.getStepZ(), pos);
                if (t == Integer.MIN_VALUE) continue;
                if (t > top) { up++; upTo = Math.min(upTo, t); }
                else if (t < top) { down++; downTo = Math.max(downTo, t); }
            }
            BlockState surface = level.getBlockState(pos.set(x, top, z));
            if (up >= 3) {
                boolean free = true;
                for (int y = top + 1; y <= upTo && free; y++) {
                    BlockState above = level.getBlockState(pos.set(x, y, z));
                    free = (above.isAir() || above.canBeReplaced()) && above.getFluidState().isEmpty();
                }
                if (!free) continue;
                BlockState under = level.getBlockState(pos.set(x, top - 1, z));
                BlockState fill = surface.is(Blocks.DIRT_PATH) || surface.is(net.minecraft.tags.BlockTags.DIRT) || !under.isSolidRender()
                    ? Blocks.DIRT.defaultBlockState() : under;
                for (int y = top; y < upTo; y++) level.setBlock(pos.set(x, y, z), fill, 2);
                level.setBlock(pos.set(x, upTo, z), surface, 2);
            } else if (down >= 3) {
                BlockState below = level.getBlockState(pos.set(x, downTo, z));
                if (!below.isSolidRender()) continue;
                BlockState over = level.getBlockState(pos.set(x, top + 1, z));
                if (!over.isAir() && over.canBeReplaced() && over.getFluidState().isEmpty()) level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
                for (int y = top; y > downTo; y--) level.setBlock(pos.set(x, y, z), Blocks.AIR.defaultBlockState(), 2);
                level.setBlock(pos.set(x, downTo, z), surface, 2);
            }
        }
    }

    /**
     * The y of the top of street column (x, z) (inside a street piece, within 3 blocks of its ground, no water
     * there) if that top is dirt path or ground a street is laid in (grass, dirt, sand, gravel, sandstone), or
     * Integer.MIN_VALUE.
     */
    private static int streetTop(WorldModel model, List<BoundingBox> streets, WorldGenLevel level, int x, int z, BlockPos.MutableBlockPos pos) {
        if (!inAny(x, z, streets)) return Integer.MIN_VALUE;
        ColumnPatch q = model.chunk(x >> 4, z >> 4);
        int i = q.index(x, z);
        if (q.hasWater(i)) return Integer.MIN_VALUE;
        for (int y = q.groundY[i] + 3; y >= q.groundY[i] - 3; y--) {
            BlockState s = level.getBlockState(pos.set(x, y, z));
            if (s.isAir() || s.canBeReplaced()) continue;
            if (!s.getFluidState().isEmpty()) return Integer.MIN_VALUE;
            boolean ground = s.is(Blocks.DIRT_PATH) || s.is(net.minecraft.tags.BlockTags.DIRT) || s.is(net.minecraft.tags.BlockTags.SAND)
                || s.is(Blocks.GRAVEL) || s.is(Blocks.SANDSTONE) || s.is(Blocks.SMOOTH_SANDSTONE) || s.is(Blocks.CUT_SANDSTONE)
                || s.is(Blocks.RED_SANDSTONE) || s.is(Blocks.SMOOTH_RED_SANDSTONE) || s.is(Blocks.SNOW_BLOCK);
            return ground ? y : Integer.MIN_VALUE;
        }
        return Integer.MIN_VALUE;
    }

    /**
     * Fewer patches in village paths (WorldSettings.fewerPathPatches; the user,
     * 2026-11-28: "drop village paths which arent path blocks by half", then, asked
     * which way: half the grass, coarse dirt and podzol patches inside a street's
     * path become dirt path). Vanilla's streets mix those into the path. A patch
     * block inside the path: the top block of a street column, grass, dirt, coarse
     * dirt, podzol or rooted dirt, with dirt path on 2 or more of its 4 sides (the
     * street's grass edge has it on one at most, so the edge stays). Half of them,
     * by position, become dirt path, a plant on one taken off. Gravel is left (a
     * village may lay it on purpose). This chunk only.
     */
    static final double PATCH_FILLED = 0.5;

    private static void fillPathPatches(WorldModel model, List<BoundingBox> streets, WorldGenLevel level, BoundingBox chunkBox, BlockPos.MutableBlockPos pos) {
        BlockPos.MutableBlockPos n = new BlockPos.MutableBlockPos();
        for (BoundingBox b : streets) {
            int x0 = Math.max(b.minX(), chunkBox.minX()), x1 = Math.min(b.maxX(), chunkBox.maxX());
            int z0 = Math.max(b.minZ(), chunkBox.minZ()), z1 = Math.min(b.maxZ(), chunkBox.maxZ());
            for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
                ColumnPatch q = model.chunk(x >> 4, z >> 4);
                int i = q.index(x, z);
                if (q.hasWater(i)) continue;
                int top = Integer.MIN_VALUE;
                for (int y = q.groundY[i] + 3; y >= q.groundY[i] - 3; y--) {
                    BlockState s = level.getBlockState(pos.set(x, y, z));
                    if (s.isAir() || s.canBeReplaced()) continue;
                    top = y;
                    break;
                }
                if (top == Integer.MIN_VALUE) continue;
                BlockState s = level.getBlockState(pos.set(x, top, z));
                if (!(s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.DIRT) || s.is(Blocks.COARSE_DIRT) || s.is(Blocks.PODZOL) || s.is(Blocks.ROOTED_DIRT))) continue;
                int paths = 0;
                for (Direction d : Direction.Plane.HORIZONTAL) if (level.getBlockState(n.setWithOffset(pos, d)).is(Blocks.DIRT_PATH)) paths++;
                if (paths < 2) continue;
                if (core.util.Hash.unit(core.util.Hash.of(model.seed ^ 0x50415448L, x, top, z)) >= PATCH_FILLED) continue;
                BlockState above = level.getBlockState(n.set(x, top + 1, z));
                if (!above.isAir() && above.canBeReplaced() && above.getFluidState().isEmpty()) level.setBlock(n, Blocks.AIR.defaultBlockState(), 2);
                level.setBlock(pos, Blocks.DIRT_PATH.defaultBlockState(), 2);
                if (LOG) PATCHES_FILLED.incrementAndGet();
            }
        }
    }

    /** Path patches filled (fillPathPatches), for the self-check's log. */
    public static final java.util.concurrent.atomic.AtomicInteger PATCHES_FILLED = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Farms' water stays in its channels (the user, 2026-11-27: "savanna farms
     * are quite broken with water spilling out of it, rise blocks around the
     * water farm source blocks so it doesnt spill"). A farm laid on a slope
     * stands over lower ground on one side, and vanilla's ground fitting
     * leaves its edge row with nothing under or beside the water there, so
     * the water flows out. For each water block of a farm in this chunk, any
     * of its four sides or the block under it that is air or a plant (not
     * solid, not water) is filled: grass (desert: sand) where open to the sky
     * above, dirt (desert: sandstone) under ground or water.
     * Writes may reach one block into a neighbouring chunk (a farm's edge on
     * the chunk line), which the world generation region allows.
     * Rejected: moving farms off slopes (the layout would change for one
     * piece kind), and draining the edge water (the farm would lose its crops' water).
     */
    private static void sealFarmWater(StructureStart start, WorldGenLevel level, BoundingBox chunkBox, boolean desert, BlockPos.MutableBlockPos pos) {
        BlockState top = (desert ? Blocks.SAND : Blocks.GRASS_BLOCK).defaultBlockState();
        BlockState under = (desert ? Blocks.SANDSTONE : Blocks.DIRT).defaultBlockState();
        BlockPos.MutableBlockPos n = new BlockPos.MutableBlockPos();
        int sealed = 0;
        for (StructurePiece p : start.getPieces()) {
            if (!(p instanceof PoolElementStructurePiece pe) || !pe.getElement().toString().contains("farm")) continue;
            BoundingBox b = p.getBoundingBox();
            if (!b.intersects(chunkBox)) continue;
            int x0 = Math.max(b.minX(), chunkBox.minX()), x1 = Math.min(b.maxX(), chunkBox.maxX());
            int z0 = Math.max(b.minZ(), chunkBox.minZ()), z1 = Math.min(b.maxZ(), chunkBox.maxZ());
            for (int y = b.minY(); y <= b.maxY(); y++) for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
                if (!level.getFluidState(pos.set(x, y, z)).is(net.minecraft.tags.FluidTags.WATER)) continue;
                for (Direction d : new Direction[] {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN}) {
                    n.setWithOffset(pos, d);
                    BlockState s = level.getBlockState(n);
                    if (!s.getFluidState().isEmpty() || !(s.isAir() || s.canBeReplaced())) continue;
                    boolean open = d != Direction.DOWN && level.getBlockState(n.above()).isAir();
                    level.setBlock(n, open ? top : under, 2);
                    sealed++;
                }
            }
        }
        if (LOG && sealed > 0) dev.resonic.Resonic.LOGGER.info("Resonic: sealed {} blocks round farm water in chunk {} {}", sealed, chunkBox.minX() >> 4, chunkBox.minZ() >> 4);
    }

    /**
     * Builds a bridge (VillageBridgePiece.postProcess) inside chunkBox: along
     * x (axisX) or z from s0 to s1, across c0 .. c1, deck heights by s, of
     * `wood`; and keeps trees TREE_CLEAR blocks from it (this chunk's trees
     * come after its structures).
     */
    static void build(WorldModel model, WorldGenLevel level, boolean axisX, int s0, int s1, int c0, int c1, int[] deck, String wood,
                      String path, int archLo, int archHi, boolean newStyle, int[] pillars, int[] lanterns, BoundingBox chunkBox) {
        Bridge br = new Bridge(axisX, s0, s1, c0, c1, deck, wood, path, List.of(), archLo, archHi, newStyle, pillars, lanterns);
        if (LOG && (axisX ? s0 : c0) >> 4 == chunkBox.minX() >> 4 && (axisX ? c0 : s0) >> 4 == chunkBox.minZ() >> 4) {
            int top = 0;
            for (int y : deck) top = Math.max(top, y);
            dev.resonic.Resonic.LOGGER.info("Resonic: village bridge at {} {}, {} long along {}, {} wood, deck {} .. {}",
                axisX ? s0 : c0, axisX ? c0 : s0, s1 - s0 + 1, axisX ? "x" : "z", wood, deck[0], top);
            if (newStyle) dev.resonic.Resonic.LOGGER.info("Resonic: new bridge: arch {} .. {}, deck {}, pillars {}, lanterns {}", archLo, archHi,
                java.util.Arrays.toString(java.util.Arrays.copyOfRange(deck, archLo, archHi + 1)), java.util.Arrays.toString(pillars), java.util.Arrays.toString(lanterns));
        }
        place(model, level, br, chunkBox, new BlockPos.MutableBlockPos());
        BoundingBox zone = footprint(br).inflatedBy(TREE_CLEAR, 0, TREE_CLEAR);
        if (zone.intersects(chunkBox)) {
            TREE_ZONES.computeIfAbsent(new ZoneKey(model, chunkBox.minX() >> 4, chunkBox.minZ() >> 4),
                k -> java.util.Collections.synchronizedList(new ArrayList<>())).add(zone);
        }
        if (newStyle) {                                                        // its snow is thinned out (bridgeSnow)
            int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
            for (int y : deck) { lo = Math.min(lo, y); hi = Math.max(hi, y); }
            BoundingBox fp = footprint(br);
            BoundingBox exact = new BoundingBox(fp.minX(), lo, fp.minZ(), fp.maxX(), hi + 5, fp.maxZ());
            if (exact.intersects(chunkBox))
                SNOW_ZONES.computeIfAbsent(new ZoneKey(model, chunkBox.minX() >> 4, chunkBox.minZ() >> 4),
                    k -> java.util.Collections.synchronizedList(new ArrayList<>())).add(exact);
        }
    }

    /**
     * Snow on the new bridges, thinned (the user, 2026-11-28: "remove 80% of snow
     * from bridges"): vanilla's freeze_top_layer, run after the bridge is built,
     * lays a layer on every plank, beam and post top in the cold; four in five of
     * the layers resting on the bridge (over the ground's own height there, so the
     * path on the ground keeps its snow) are taken off again, chosen by position
     * (the same however the world's chunks come). Run with the snow drift
     * (ResonicChunkGenerator.driftSnow), after vanilla's snow, for this chunk only.
     * Rejected: no snow at all on bridges (a snowy village's bridge looked bare).
     */
    static final double BRIDGE_SNOW_KEPT = 0.2;

    public static void bridgeSnow(WorldModel model, net.minecraft.world.level.chunk.ChunkAccess chunk) {
        List<BoundingBox> zones = SNOW_ZONES.get(new ZoneKey(model, chunk.getPos().x, chunk.getPos().z));
        if (zones == null) return;
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        List<BoundingBox> copy;
        synchronized (zones) { copy = new ArrayList<>(zones); }
        for (BoundingBox b : copy) {
            for (int z = Math.max(b.minZ(), z0); z <= Math.min(b.maxZ(), z0 + 15); z++) for (int x = Math.max(b.minX(), x0); x <= Math.min(b.maxX(), x0 + 15); x++) {
                ColumnPatch p = model.chunk(x >> 4, z >> 4);
                int ground = p.groundY[p.index(x, z)];
                for (int y = b.minY(); y <= b.maxY(); y++) {
                    if (y - 1 <= ground || !chunk.getBlockState(pos.set(x, y, z)).is(Blocks.SNOW)) continue;
                    if (core.util.Hash.unit(core.util.Hash.of(model.seed ^ 0x534E4F57L, x, y, z)) < BRIDGE_SNOW_KEPT) continue;
                    chunk.setBlockState(pos, Blocks.AIR.defaultBlockState());
                }
            }
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<ZoneKey, List<BoundingBox>> SNOW_ZONES = new java.util.concurrent.ConcurrentHashMap<>();

    /** Street and building boxes of a village start: [0] streets, [1] buildings (pieces over HOUSE_MIN_AREA columns). */
    private static List<List<BoundingBox>> boxes(StructureStart start) {
        List<BoundingBox> streets = new ArrayList<>(), buildings = new ArrayList<>();
        for (StructurePiece p : start.getPieces()) {
            BoundingBox b = p.getBoundingBox();
            if (p instanceof PoolElementStructurePiece pe && pe.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING) streets.add(b);
            else if (b.getXSpan() * b.getZSpan() > HOUSE_MIN_AREA) buildings.add(b);
        }
        return List.of(streets, buildings);
    }

    /**
     * No tree within TREE_CLEAR blocks of a bridge (the user, 2026-11-27:
     * "keep trees away from the starts and ends of bridges (no trees within 2
     * blocks)"; then "the way u are removing trees near bridges looks weird,
     * try a better way that straight up doesnt let them spawn"). A tree whose
     * trunk would stand in a bridge's zone is never placed
     * (TreeFeatureMixin). Zones by chunk, registered as the village is placed
     * in it, which is before its trees. (Felling grown trees, rejected, left
     * gaps in neighbouring trees' leaves.)
     */
    public static boolean noTreeAt(WorldModel model, int x, int z) {
        List<BoundingBox> zones = TREE_ZONES.get(new ZoneKey(model, x >> 4, z >> 4));
        if (zones == null) return false;
        synchronized (zones) {
            for (BoundingBox b : zones) if (x >= b.minX() && x <= b.maxX() && z >= b.minZ() && z <= b.maxZ()) return true;
        }
        return false;
    }

    /**
     * The structure manager of the chunk being decorated (ResonicChunkGenerator.applyBiomeDecoration),
     * for features placed before the village's own pieces (nearVillageStreet).
     */
    public static final ThreadLocal<net.minecraft.world.level.StructureManager> DECORATING = new ThreadLocal<>();

    /**
     * Will a village street run within r blocks of column (o.x, o.z)? For features placed in an earlier
     * step than villages (old-growth taiga's boulders, BlockBlobFeatureMixin), where onVillageWay finds no
     * dirt path yet: the streets (terrain-matching pieces) of every village start touching the chunk.
     */
    public static boolean nearVillageStreet(WorldGenLevel level, BlockPos o, int r) {
        net.minecraft.world.level.StructureManager sm = DECORATING.get();
        if (sm == null) return false;
        WorldModel model = ResonicChunkGenerator.modelOf(level.getLevel().getChunkSource().randomState());
        if (model == null) return false;
        var reg = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        for (StructureStart start : sm.startsForStructure(new net.minecraft.world.level.ChunkPos(o), s -> {
            Identifier id = reg.getKey(s);
            return id != null && id.getPath().startsWith("village");
        })) {
            for (BoundingBox b : boxes(start).get(0)) {
                if (o.getX() >= b.minX() - r && o.getX() <= b.maxX() + r && o.getZ() >= b.minZ() - r && o.getZ() <= b.maxZ() + r) return true;
            }
        }
        return false;
    }

    /** Blocks round a tree's or mushroom's root that must hold no dirt path (onVillageWay). */
    static final int PLANT_PATH_CLEAR = 2;

    /**
     * Would a tree or a mushroom rooted at o stand on a village way (Resonic
     * worlds only)? Within TREE_CLEAR blocks of a village bridge
     * (WorldSettings.villageBridges), or with dirt path within PLANT_PATH_CLEAR
     * blocks at its ground or up to 2 below (WorldSettings.villageInteriors).
     * Trees (TreeFeatureMixin) first; mushrooms too (MushroomFeatureMixin; the
     * user, 2026-11-28: "we removed trees near paths or bridges previously,
     * now, remove mushrooms as well").
     */
    public static boolean onVillageWay(WorldGenLevel level, BlockPos o) {
        WorldModel model = ResonicChunkGenerator.modelOf(level.getLevel().getChunkSource().randomState());
        if (model == null || !model.settings.villageBridges) return false;
        if (noTreeAt(model, o.getX(), o.getZ())) return true;
        if (!model.settings.villageInteriors) return false;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int dy = -2; dy <= 0; dy++) for (int dz = -PLANT_PATH_CLEAR; dz <= PLANT_PATH_CLEAR; dz++) for (int dx = -PLANT_PATH_CLEAR; dx <= PLANT_PATH_CLEAR; dx++) {
            if (level.getBlockState(p.set(o.getX() + dx, o.getY() + dy, o.getZ() + dz)).is(Blocks.DIRT_PATH)) return true;
        }
        return false;
    }

    private record ZoneKey(WorldModel model, int cx, int cz) {}
    private static final java.util.concurrent.ConcurrentHashMap<ZoneKey, List<BoundingBox>> TREE_ZONES = new java.util.concurrent.ConcurrentHashMap<>();

    /** Forgets the zones of one model (BorderStatsRun, done with another seed's model). */
    public static void forget(WorldModel model) {
        TREE_ZONES.keySet().removeIf(k -> k.model() == model);
        SNOW_ZONES.keySet().removeIf(k -> k.model() == model);
    }

    /** Forgets the tree zones (server stop). */
    public static void clear() {
        TREE_ZONES.clear();
        SNOW_ZONES.clear();
    }

    /** No tree within this many blocks of a bridge. */
    static final int TREE_CLEAR = 2;

    /**
     * The block a village's bridge paths are laid in, by the village (its id or
     * first piece's name): smooth sandstone in desert villages, as their own
     * streets (the user, 2026-11-27: "bridge paths are always dirt paths, but
     * for desert villages they should be smooth sandstone"); dirt path
     * elsewhere.
     */
    static String pathFor(String village) {
        return village.contains("desert") ? "smooth_sandstone" : "dirt_path";
    }

    /**
     * `path` on the top soil block of column (x, z) near ground height g,
     * clearing a plant on it. Soil: grass, dirt, podzol; and sand and
     * sandstone (a desert's ground, which a dirt path was never laid on).
     */
    private static void lay(WorldGenLevel level, BlockPos.MutableBlockPos pos, int x, int z, int g, BlockState path) {
        for (int y = g + 2; y >= g - 1; y--) {
            BlockState s = level.getBlockState(pos.set(x, y, z));
            if (s.is(path.getBlock())) return;
            if (!(s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.DIRT) || s.is(Blocks.COARSE_DIRT) || s.is(Blocks.PODZOL)
                || s.is(Blocks.SAND) || s.is(Blocks.RED_SAND) || s.is(Blocks.SANDSTONE))) continue;
            BlockState above = level.getBlockState(pos.set(x, y + 1, z));
            if (!above.isAir() && !above.canBeReplaced()) return;                // something stands on it
            if (!above.isAir()) level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            level.setBlock(pos.set(x, y, z), path, 2);
            return;
        }
    }

    private static boolean isVillage(StructureStart start, WorldGenLevel level) {
        return villageId(start, level).startsWith("village");
    }

    private static String villageId(StructureStart start, WorldGenLevel level) {
        Identifier id = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getKey(start.getStructure());
        return id == null ? "" : id.getPath();
    }

    private static boolean inAny(int x, int z, List<BoundingBox> boxes) {
        for (BoundingBox b : boxes) if (x >= b.minX() && x <= b.maxX() && z >= b.minZ() && z <= b.maxZ()) return true;
        return false;
    }

    /** True if column (x, z) lies in a street piece and in no other piece. */
    private static boolean onStreet(int x, int z, List<BoundingBox> streets, List<BoundingBox> others) {
        boolean in = false;
        for (BoundingBox b : streets) in |= x >= b.minX() && x <= b.maxX() && z >= b.minZ() && z <= b.maxZ();
        if (!in) return false;
        for (BoundingBox b : others) if (x >= b.minX() && x <= b.maxX() && z >= b.minZ() && z <= b.maxZ()) return false;
        return true;
    }

    /** The bridge's area (x, z; y unbounded). */
    private static BoundingBox footprint(Bridge b) {
        return b.axisX() ? new BoundingBox(b.s0(), -4096, b.c0(), b.s1(), 4096, b.c1())
                         : new BoundingBox(b.c0(), -4096, b.s0(), b.c1(), 4096, b.s1());
    }

    /**
     * Inland water: any wet column but the sea's. (River or lake flags only
     * at first: other water, a creek's, counted as dry ground, and the path
     * laid on its surface was turned into grass there, a dam across the
     * creek; the user, seed 7433182038201517966 at 359 118 -282.)
     */
    private static boolean wet(ColumnPatch p, int i) {
        return p.hasWater(i) && (p.flags[i] & ColumnPatch.OCEAN) == 0;
    }

    private static boolean wetAt(WorldModel model, int x, int z) {
        ColumnPatch p = model.chunk(x >> 4, z >> 4);
        return wet(p, p.index(x, z));
    }

    private static boolean isPlanks(BlockState s) {
        return s.is(net.minecraft.tags.BlockTags.PLANKS);
    }

    /**
     * Wood for a village (by its id: village_plains, village_taiga,
     * village_snowy, village_savanna, village_desert; any biome name works
     * too): spruce in the cold, acacia in savannas, birch by deserts (pale,
     * like sand); oak elsewhere.
     */
    static String woodFor(String biome) {
        if (biome.contains("taiga") || biome.contains("snowy") || biome.contains("grove") || biome.contains("frozen") || biome.contains("ice")) return "spruce";
        if (biome.contains("savanna")) return "acacia";
        if (biome.contains("desert") || biome.contains("badlands") || biome.contains("birch")) return "birch";
        if (biome.contains("jungle") || biome.contains("bamboo")) return "jungle";
        if (biome.contains("dark_forest")) return "dark_oak";
        if (biome.contains("cherry")) return "cherry";
        if (biome.contains("mangrove") || biome.contains("swamp")) return "mangrove";
        if (biome.contains("pale")) return "pale_oak";
        return "oak";
    }

    private static Block block(String wood, String kind) {
        Block b = BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(wood + "_" + kind));
        return b == Blocks.AIR ? BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace("oak_" + kind)) : b;
    }

    /**
     * The bridge's blocks inside chunkBox: a deck of planks, stairs on the
     * walkway where it rises a block, fences along both sides (joined along
     * the bridge); air above the deck (4 blocks: no street grass, flowers or
     * leaves left on it) and under it down to the water or the ground; the
     * water under it as the river has it.
     */
    /**
     * The new style (WorldSettings.newBridges; designed by the user in
     * tools/bridge-visualizer.html, 2026-11-28, whose "New" style this follows
     * block for block; the shape and the pillar and lantern columns from
     * BridgeLayout, saved with the piece). Three wide: the two outer columns
     * alike, the middle one the walkway.
     *  - Outer: a beam of wood blocks (bark on every side) of the village's wood,
     *    one high, two beside a column a level up (the rail steps up before the
     *    walk does); fences on it, joined along the bridge where the next rail is
     *    at the same height; a top-half trapdoor under every beam block with air
     *    beneath. A pillar column is upright logs from the river bed or ground all
     *    the way up through the beam, and on up as a post in place of the fence
     *    where the deck is level POST_FLAT blocks each side. Lanterns on the
     *    fence, or on the post.
     *  - Walkway: planks; where it rises a block after a flat stretch a bottom slab
     *    on the lower block (a half step), where it keeps climbing stairs; a plank
     *    under a half step with air or water beneath is a top slab instead.
     *  - Under the deck the river's water, air over it; on land air down to the
     *    ground; 4 blocks of air over the deck first. Outside the arch the path on
     *    the ground.
     */
    static final int POST_FLAT = 2;

    private static void placeNew(WorldModel model, WorldGenLevel level, Bridge br, BoundingBox chunkBox, BlockPos.MutableBlockPos pos, BlockState path) {
        String w = br.wood();
        BlockState planks = block(w, "planks").defaultBlockState();
        BlockState wood = block(w, "wood").defaultBlockState();
        BlockState log = block(w, "log").defaultBlockState();
        if (log.hasProperty(net.minecraft.world.level.block.RotatedPillarBlock.AXIS))
            log = log.setValue(net.minecraft.world.level.block.RotatedPillarBlock.AXIS, Direction.Axis.Y);
        BlockState slabBottom = block(w, "slab").defaultBlockState().setValue(net.minecraft.world.level.block.SlabBlock.TYPE, net.minecraft.world.level.block.state.properties.SlabType.BOTTOM);
        BlockState slabTop = slabBottom.setValue(net.minecraft.world.level.block.SlabBlock.TYPE, net.minecraft.world.level.block.state.properties.SlabType.TOP);
        Block stairs = block(w, "stairs"), fence = block(w, "fence");
        BlockState trapdoor = block(w, "trapdoor").defaultBlockState()
            .setValue(net.minecraft.world.level.block.TrapDoorBlock.HALF, net.minecraft.world.level.block.state.properties.Half.TOP)
            .setValue(net.minecraft.world.level.block.TrapDoorBlock.OPEN, false);
        BlockState lantern = Blocks.LANTERN.defaultBlockState();
        Direction up = br.axisX() ? Direction.EAST : Direction.SOUTH;
        int[] deck = br.deck();
        int a0 = br.archLo(), a1 = br.archHi();
        java.util.Set<Integer> pillars = new java.util.HashSet<>(), lanterns = new java.util.HashSet<>();
        for (int k : br.pillars()) pillars.add(k);
        for (int k : br.lanterns()) lanterns.add(k);
        java.util.function.IntUnaryOperator d = k -> k >= a0 && k <= a1 ? deck[k] : Integer.MIN_VALUE;   // the deck, none off the arch
        // Where the outer rail runs at k: a block over the beam, two where the beam is doubled.
        java.util.function.IntPredicate doubled = k -> d.applyAsInt(k + 1) == deck[k] + 1 || d.applyAsInt(k - 1) == deck[k] + 1;
        java.util.function.IntUnaryOperator rail = k -> deck[k] + (doubled.test(k) ? 2 : 1);
        for (int s = br.s0(); s <= br.s1(); s++) {
            int k = s - br.s0(), y = deck[k];
            if (k < a0 || k > a1) {                                           // the street on to the river: path on the ground
                for (int c = br.c0(); c <= br.c1(); c++) {
                    int x = br.axisX() ? s : c, z = br.axisX() ? c : s;
                    if (x < chunkBox.minX() || x > chunkBox.maxX() || z < chunkBox.minZ() || z > chunkBox.maxZ()) continue;
                    ColumnPatch p = model.chunk(x >> 4, z >> 4);
                    lay(level, pos, x, z, p.groundY[p.index(x, z)], path);
                }
                continue;
            }
            int prevY = k > a0 ? deck[k - 1] : y, nextY = k < a1 ? deck[k + 1] : y;
            boolean pillar = pillars.contains(k);
            boolean level2 = true;                                            // level POST_FLAT blocks each side
            for (int i = -POST_FLAT; i <= POST_FLAT; i++) {
                int dy = d.applyAsInt(k + i);
                if (dy != Integer.MIN_VALUE && dy != y) level2 = false;
            }
            for (int c = br.c0(); c <= br.c1(); c++) {
                int x = br.axisX() ? s : c, z = br.axisX() ? c : s;
                if (x < chunkBox.minX() || x > chunkBox.maxX() || z < chunkBox.minZ() || z > chunkBox.maxZ()) continue;
                if (inAny(x, z, br.keepOut())) continue;
                ColumnPatch p = model.chunk(x >> 4, z >> 4);
                int i = p.index(x, z);
                boolean wet = wet(p, i);
                for (int yy = p.groundY[i] + 1; yy < y; yy++)
                    level.setBlock(pos.set(x, yy, z), wet && yy <= p.waterY[i] ? RiverWater.at(p, i, yy) : Blocks.AIR.defaultBlockState(), 2);
                for (int yy = y + 1; yy <= y + 4; yy++) level.setBlock(pos.set(x, yy, z), Blocks.AIR.defaultBlockState(), 2);
                boolean side = c == br.c0() || c == br.c1();
                if (side) {
                    BlockState beam = pillar ? log : wood;
                    level.setBlock(pos.set(x, y, z), beam, 2);
                    int r = rail.applyAsInt(k);
                    if (r == y + 2) level.setBlock(pos.set(x, y + 1, z), beam, 2);
                    if (pillar && level2) {
                        level.setBlock(pos.set(x, r, z), log, 2);
                    } else {
                        // Joined along the bridge to whatever solid stands beside it at this
                        // height (the user, 2026-11-28: "update their fences so they connect
                        // properly to the blocks besides them"): the next rail (a fence or a
                        // post), the beam where the bridge steps up (a wood block or a pillar's
                        // log), or the bank's ground past the arch's end. (Joined only to a
                        // rail at the same height, as first written, a rail's end beside a step
                        // stood unjoined.) Set here: blocks placed at world generation do not
                        // update their neighbours.
                        final int cc = c, rr = r;
                        java.util.function.IntPredicate solid = j -> {
                            if (j >= a0 && j <= a1) {
                                return deck[j] == rr || doubled.test(j) && deck[j] + 1 == rr || rail.applyAsInt(j) == rr;
                            }
                            int xs = br.axisX() ? br.s0() + j : cc, zs = br.axisX() ? cc : br.s0() + j;
                            ColumnPatch q = model.chunk(xs >> 4, zs >> 4);
                            return rr <= q.groundY[q.index(xs, zs)];
                        };
                        boolean back = solid.test(k - 1), ahead = solid.test(k + 1);
                        BlockState f = fence.defaultBlockState();
                        if (br.axisX()) f = f.setValue(CrossCollisionBlock.WEST, back).setValue(CrossCollisionBlock.EAST, ahead);
                        else f = f.setValue(CrossCollisionBlock.NORTH, back).setValue(CrossCollisionBlock.SOUTH, ahead);
                        level.setBlock(pos.set(x, r, z), f, 2);
                    }
                    if (lanterns.contains(k)) level.setBlock(pos.set(x, r + 1, z), lantern, 2);
                    int floor = wet ? p.waterY[i] : p.groundY[i];             // what lies under the deck here
                    if (pillar) {
                        for (int yy = p.groundY[i] + 1; yy < y; yy++) level.setBlock(pos.set(x, yy, z), log, 2);   // down to the bed, or the ground
                    } else if (y - 1 > floor) {
                        level.setBlock(pos.set(x, y - 1, z), trapdoor, 2);
                    }
                } else {
                    boolean halfStep = false;
                    if (nextY == y + 1) {
                        boolean steep = d.applyAsInt(k + 2) >= y + 2 || prevY == y - 1;
                        if (steep) level.setBlock(pos.set(x, y + 1, z), stairs.defaultBlockState().setValue(StairBlock.FACING, up), 2);
                        else { level.setBlock(pos.set(x, y + 1, z), slabBottom, 2); halfStep = true; }
                    } else if (prevY == y + 1) {
                        boolean steep = d.applyAsInt(k - 2) >= y + 2 || nextY == y - 1;
                        if (steep) level.setBlock(pos.set(x, y + 1, z), stairs.defaultBlockState().setValue(StairBlock.FACING, up.getOpposite()), 2);
                        else { level.setBlock(pos.set(x, y + 1, z), slabBottom, 2); halfStep = true; }
                    }
                    // A plank under a half step with air or water beneath: a top slab.
                    boolean open = wet || p.groundY[i] < y - 1;
                    level.setBlock(pos.set(x, y, z), halfStep && open ? slabTop : planks, 2);
                }
            }
            if (LOG) dumpColumn(level, br, s, k, chunkBox, pos);
        }
    }

    /** Self-checks: one bridge column's blocks, outer and middle, from 4 under the deck to 3 over it (bottom to top). */
    private static void dumpColumn(WorldGenLevel level, Bridge br, int s, int k, BoundingBox chunkBox, BlockPos.MutableBlockPos pos) {
        int y = br.deck()[k];
        StringBuilder sb = new StringBuilder();
        for (int c : new int[] {br.c0(), br.c0() + 1}) {
            int x = br.axisX() ? s : c, z = br.axisX() ? c : s;
            if (x < chunkBox.minX() || x > chunkBox.maxX() || z < chunkBox.minZ() || z > chunkBox.maxZ()) return;
            sb.append(c == br.c0() ? " outer:" : " middle:");
            for (int yy = y - 4; yy <= y + 3; yy++) {
                BlockState b = level.getBlockState(pos.set(x, yy, z));
                String n = BuiltInRegistries.BLOCK.getKey(b.getBlock()).getPath().replace(br.wood() + "_", "");
                if (b.hasProperty(net.minecraft.world.level.block.SlabBlock.TYPE)) n += "(" + b.getValue(net.minecraft.world.level.block.SlabBlock.TYPE) + ")";
                if (b.getBlock() instanceof net.minecraft.world.level.block.FenceBlock)   // which way it joins along the bridge: < back, > ahead
                    n += "(" + (b.getValue(br.axisX() ? CrossCollisionBlock.WEST : CrossCollisionBlock.NORTH) ? "<" : "")
                        + (b.getValue(br.axisX() ? CrossCollisionBlock.EAST : CrossCollisionBlock.SOUTH) ? ">" : "") + ")";
                if (b.hasProperty(net.minecraft.world.level.block.TrapDoorBlock.HALF) && b.getBlock() instanceof net.minecraft.world.level.block.TrapDoorBlock) n += "(" + b.getValue(net.minecraft.world.level.block.TrapDoorBlock.HALF) + ")";
                sb.append(' ').append(n);
            }
        }
        dev.resonic.Resonic.LOGGER.info("Resonic: bridge column k={} deck {}{}", k, y, sb);
    }

    private static void place(WorldModel model, WorldGenLevel level, Bridge br, BoundingBox chunkBox, BlockPos.MutableBlockPos pos) {
        BlockState planks = block(br.wood(), "planks").defaultBlockState();
        Block stairs = block(br.wood(), "stairs"), fence = block(br.wood(), "fence");
        Direction up = br.axisX() ? Direction.EAST : Direction.SOUTH;
        boolean narrow = br.c1() - br.c0() < 2;
        Block pathBlock = BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(br.path()));
        BlockState path = (pathBlock == Blocks.AIR ? Blocks.DIRT_PATH : pathBlock).defaultBlockState();
        if (br.newStyle()) { placeNew(model, level, br, chunkBox, pos, path); return; }
        for (int s = br.s0(); s <= br.s1(); s++) {
            int k = s - br.s0(), y = br.deck()[k];
            if (k < br.archLo() || k > br.archHi()) {                     // the street on to the river: path on the ground
                for (int c = br.c0(); c <= br.c1(); c++) {
                    int x = br.axisX() ? s : c, z = br.axisX() ? c : s;
                    if (x < chunkBox.minX() || x > chunkBox.maxX() || z < chunkBox.minZ() || z > chunkBox.maxZ()) continue;
                    ColumnPatch p = model.chunk(x >> 4, z >> 4);
                    lay(level, pos, x, z, p.groundY[p.index(x, z)], path);
                }
                continue;
            }
            int prev = k > br.archLo() ? br.deck()[k - 1] : y;
            int next = k < br.archHi() ? br.deck()[k + 1] : y;
            for (int c = br.c0(); c <= br.c1(); c++) {
                int x = br.axisX() ? s : c, z = br.axisX() ? c : s;
                if (x < chunkBox.minX() || x > chunkBox.maxX() || z < chunkBox.minZ() || z > chunkBox.maxZ()) continue;
                if (inAny(x, z, br.keepOut())) continue;                     // never into a house, lamp or well
                ColumnPatch p = model.chunk(x >> 4, z >> 4);
                int i = p.index(x, z);
                boolean wet = wet(p, i);
                // Under the deck: the river's water, air over it; on land air down to the ground.
                for (int yy = p.groundY[i] + 1; yy < y; yy++) {
                    level.setBlock(pos.set(x, yy, z), wet && yy <= p.waterY[i] ? RiverWater.at(p, i, yy) : Blocks.AIR.defaultBlockState(), 2);
                }
                level.setBlock(pos.set(x, y, z), planks, 2);
                for (int yy = y + 1; yy <= y + 4; yy++) level.setBlock(pos.set(x, yy, z), Blocks.AIR.defaultBlockState(), 2);
                boolean side = !narrow && (c == br.c0() || c == br.c1());
                boolean end = k == br.archLo() || k == br.archHi();
                if (side && !end) {
                    BlockState f = fence.defaultBlockState();
                    if (br.axisX()) f = f.setValue(CrossCollisionBlock.EAST, true).setValue(CrossCollisionBlock.WEST, true);
                    else f = f.setValue(CrossCollisionBlock.NORTH, true).setValue(CrossCollisionBlock.SOUTH, true);
                    // A rise: the rail steps up with the deck (a plank under it).
                    int fy = y + 1;
                    if (next > y || prev > y) { level.setBlock(pos.set(x, fy, z), planks, 2); fy++; }
                    level.setBlock(pos.set(x, fy, z), f, 2);
                } else if (!side) {
                    if (next == y + 1) level.setBlock(pos.set(x, y + 1, z), stairs.defaultBlockState().setValue(StairBlock.FACING, up), 2);
                    else if (prev == y + 1) level.setBlock(pos.set(x, y + 1, z), stairs.defaultBlockState().setValue(StairBlock.FACING, up.getOpposite()), 2);
                }
            }
        }
    }
}
