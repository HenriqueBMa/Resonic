package dev.resonic.world;

import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import dev.resonic.world.density.ResonicDensity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * Wraps the vanilla aquifer so that it only decides fluids BELOW the terrain
 * surface. Above the surface the answer comes from ColumnPatch: water up to
 * the column's water level, air above.
 *
 * Why: the vanilla aquifer works on a coarse jittered lattice. In the open
 * space of a river channel it would sometimes put its own water table, or
 * solid "barrier" blocks between two water tables, which shows up as dirt
 * plugs in rivers and water above the intended level. (Found by SelfCheck.)
 * Underground it is left alone, so caves keep vanilla's local water levels.
 *
 * Carvers use the same aquifer, so a canyon cutting through a river also gets
 * river water at the right level.
 */
public final class SurfaceWaterAquifer implements Aquifer {
    private static final BlockState WATER = Blocks.WATER.defaultBlockState();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final BlockState LAVA = Blocks.LAVA.defaultBlockState();

    private final Aquifer delegate;
    private final WorldModel model;
    private boolean lastWasOurs;

    public SurfaceWaterAquifer(Aquifer delegate, WorldModel model) {
        this.delegate = delegate;
        this.model = model;
    }

    @Override
    public BlockState computeSubstance(DensityFunction.FunctionContext ctx, double density) {
        if (density <= 0.0) {
            int x = ctx.blockX(), y = ctx.blockY(), z = ctx.blockZ();
            ColumnPatch p = ResonicDensity.patch(model, x, z);
            int i = ResonicDensity.index(x, z);
            if (y > p.groundY[i]) {
                lastWasOurs = true;
                if (p.hasLava(i) && y <= p.lavaY[i]) return RiverWater.lavaAt(p, i, y);   // volcanic lava (core.terrain.LavaFlows), settled, at rest
                return p.hasWater(i) && y <= p.waterY[i] ? RiverWater.at(p, i, y) : AIR;
            }
            // Carvers (tunnels, ravines) ask with density 0 and leave the block
            // alone when the answer is null (WorldCarver.getCarveState). During
            // the noise fill this branch is not reached for shielded blocks:
            // resonic:shield makes their density positive.
            if (Shield.protects(Shield.prepare(model, p), i, y)) {
                lastWasOurs = true;
                return null;
            }
        }
        lastWasOurs = false;
        return delegate.computeSubstance(ctx, density);
    }

    @Override
    public boolean shouldScheduleFluidUpdate() {
        // Our water is placed at rest; it must not be ticked at generation.
        return !lastWasOurs && delegate.shouldScheduleFluidUpdate();
    }
}
