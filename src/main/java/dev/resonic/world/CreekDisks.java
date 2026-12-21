package dev.resonic.world;

import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.configurations.DiskConfiguration;

/**
 * Sand, gravel and clay disks (vanilla's disk_sand, disk_gravel, disk_clay:
 * DiskFeature, radius up to 6) start on the bed of any water and replace dirt
 * and grass in a whole circle, banks included. Vanilla rivers are wide, so
 * that rarely shows; a 2-block Resonic creek got a sand circle 13 blocks
 * across (user: "looks weird for a small mountain creek"). In Resonic worlds,
 * a disk that starts in river or lake water reaches only:
 *   - water columns, if the water around its start is small (less than
 *     WIDE_SHARE of the 9 x 9 columns around it): creeks and small ponds;
 *   - water columns and dry ground within BANK blocks of the water, if it is
 *     wide (rivers, lakes): sandy and gravelly edges stay narrow; but no dry
 *     column that stands ResonicChunkGenerator.CLIFF_STEP or more above a
 *     neighbour (the edge of a drop: the lip of a waterfall, where sand
 *     showed on top of the cliff; seed 2026 at 2285 -1457).
 * Disks in the sea, and disks that do not start in water, are left alone,
 * except that a SAND disk (anywhere) never reaches a stony shore column (the
 * user: sand patches in the water in front of stony cliffs; since
 * 2026-11-20, together with the stony shore reaching further out to sea,
 * core.terrain.Coast). Gravel and clay disks suit a stony shore and stay.
 * Decided from ColumnPatch (the planned water) and the biomes, so the result
 * does not depend on which chunks exist yet.
 */
public final class CreekDisks {
    private CreekDisks() {}

    /** Share of the 9 x 9 columns around a disk's start that must be water for it to count as wide water. */
    static final double WIDE_SHARE = 0.5;
    /** How far a disk on wide water may reach onto dry ground (blocks from the water, ColumnPatch.waterDist). */
    static final int BANK = 2;

    /**
     * A disk being placed under the Resonic rule: creek true if it starts in
     * river or lake water (then wide says how much water is round it), sand
     * true if it lays sand.
     */
    public record Disk(WorldModel model, WorldGenLevel level, boolean creek, boolean wide, boolean sand) {
        /** True if the disk may change column (x, z) at height y. */
        public boolean allows(int x, int y, int z) {
            if (sand && level.getBiome(new BlockPos(x, y, z)).is(Biomes.STONY_SHORE)) return false;
            if (!creek) return true;
            ColumnPatch p = model.chunk(x >> 4, z >> 4);
            int i = ((z & 15) << 4) | (x & 15);
            if (p.hasWater(i)) return true;
            return wide && p.waterDist[i] <= BANK
                && ResonicChunkGenerator.lowestNeighbourSurface(model, x, z) > p.groundY[i] - ResonicChunkGenerator.CLIFF_STEP;
        }
    }

    /** The rule for a disk starting at origin, or null where vanilla's behaviour stays. */
    public static Disk begin(WorldGenLevel level, BlockPos origin, DiskConfiguration config) {
        WorldModel model = ResonicChunkGenerator.modelOf(level.getLevel().getChunkSource().randomState());
        if (model == null) return null;
        // What the disk lays, asked of its block provider with a random of its
        // own (the feature's random stays as vanilla uses it). Sand disks give
        // sand, or sandstone where the block under is air.
        BlockState lays = config.stateProvider().getState(level, RandomSource.create(0L), origin);
        boolean sand = lays.is(Blocks.SAND) || lays.is(Blocks.SANDSTONE) || lays.is(Blocks.RED_SAND) || lays.is(Blocks.RED_SANDSTONE);
        int ox = origin.getX(), oz = origin.getZ();
        ColumnPatch p = model.chunk(ox >> 4, oz >> 4);
        int i = ((oz & 15) << 4) | (ox & 15);
        boolean creek = p.hasWater(i) && (p.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0;
        if (!creek) return sand ? new Disk(model, level, false, false, true) : null;
        int water = 0;
        for (int dz = -4; dz <= 4; dz++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = ox + dx, z = oz + dz;
                ColumnPatch q = model.chunk(x >> 4, z >> 4);
                if (q.hasWater(((z & 15) << 4) | (x & 15))) water++;
            }
        }
        return new Disk(model, level, true, water >= WIDE_SHARE * 81, sand);
    }
}
