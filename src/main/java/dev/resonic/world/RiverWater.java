package dev.resonic.world;

import core.rivers.ColumnPatch;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The water block for each height of a wet column (see ColumnPatch):
 * still water up to poolY, falling water above it, and a flowing block of
 * level flow[i] on top when poolY < waterY. These are exactly the states
 * vanilla water settles into at the foot of a step, so placing them at rest
 * (without fluid ticks) gives the same picture as if the water had flowed
 * there, and a later block update does not change it.
 */
public final class RiverWater {
    private RiverWater() {}

    public static final BlockState SOURCE = Blocks.WATER.defaultBlockState();
    /** LiquidBlock.LEVEL 8 = falling water. */
    private static final BlockState FALLING = SOURCE.setValue(LiquidBlock.LEVEL, 8);
    private static final BlockState[] FLOWING = new BlockState[8];

    static {
        for (int d = 1; d <= 7; d++) FLOWING[d] = SOURCE.setValue(LiquidBlock.LEVEL, d);
    }

    private static final BlockState[] LAVA = new BlockState[9];

    static {
        for (int d = 0; d <= 8; d++) LAVA[d] = Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, d);
    }

    /**
     * Lava state at height y of column i (ColumnPatch.lavaLevel: sources, falling
     * lava under a step, a flowing top), or null where there is none. As with
     * water, the states vanilla lava settles into, so they stay without ticks.
     */
    public static BlockState lavaAt(ColumnPatch p, int i, int y) {
        int lv = p.lavaLevel(i, y);
        return lv < 0 ? null : LAVA[lv];
    }

    /** Water state at height y of wet column i (y must be in groundY+1 .. waterY). */
    public static BlockState at(ColumnPatch p, int i, int y) {
        if (y <= p.poolY[i]) return SOURCE;
        if (y < p.waterY[i]) return FALLING;
        int d = p.flow[i];
        return d >= 1 && d <= 7 ? FLOWING[d] : SOURCE;
    }
}
