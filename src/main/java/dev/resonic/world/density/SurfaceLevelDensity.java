package dev.resonic.world.density;

import com.mojang.serialization.MapCodec;
import core.terrain.WorldModel;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * resonic:surface_level — the ground y of the column, as a number; at chunk
 * corners the LOWEST ground of the four chunks sharing the corner. Feeds the
 * router's preliminary_surface_level slot (aquifers and surface rules use it
 * to tell "near the real surface" from "in a cave").
 *
 * Why the corners: surface rules paint soil only above the preliminary
 * surface, which vanilla interpolates between the four corners of each chunk
 * (16 blocks apart), less a few blocks. A river bed or a narrow valley floor
 * in the middle of a chunk whose corners lie on its banks was below that and
 * stayed bare stone (self-check near the origin of seed 2026, 2026-11-19: 45
 * river and lake beds of plain stone in plains, under 3 blocks of water).
 * With the lowest ground of the four chunks at each corner, the
 * interpolation stays under every column of the chunk. Elsewhere (aquifers
 * sample anywhere) the column's own ground, as before: taking the lowest of
 * a 32-block square at every query made chunks 2.5 times slower to generate.
 */
public final class SurfaceLevelDensity extends ResonicDensity {
    public static final KeyDispatchDataCodec<SurfaceLevelDensity> CODEC =
        KeyDispatchDataCodec.of(MapCodec.unit(() -> new SurfaceLevelDensity(null)));

    private SurfaceLevelDensity(WorldModel model) {
        super(model);
    }

    @Override
    protected ResonicDensity bind(WorldModel model) {
        return new SurfaceLevelDensity(model);
    }

    @Override
    public double compute(DensityFunction.FunctionContext ctx) {
        if (model == null) return 0;
        int x = ctx.blockX(), z = ctx.blockZ();
        if ((x & 15) != 0 || (z & 15) != 0) return patch(model, x, z).groundY[index(x, z)];
        int lowest = Integer.MAX_VALUE;                     // a chunk corner: the four chunks around it
        for (int cz = (z >> 4) - 1; cz <= z >> 4; cz++) {
            for (int cx = (x >> 4) - 1; cx <= x >> 4; cx++) {
                short[] g = model.chunk(cx, cz).groundY;
                for (int i = 0; i < 256; i++) lowest = Math.min(lowest, g[i]);
            }
        }
        return lowest;
    }

    @Override
    public double minValue() {
        return -2032;
    }

    @Override
    public double maxValue() {
        return 2032;
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        return CODEC;
    }
}
