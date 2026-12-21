package dev.resonic.world.density;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import core.terrain.WorldModel;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * resonic:surface — (groundY + bias + 0.5 - y) * scale.
 * Positive below the terrain surface, negative above, exact per block.
 * JSON: {"type":"resonic:surface","scale":0.15,"bias":0}
 *
 * "low_radius" (blocks, default 0): the ground taken is the lowest within
 * that square round the column (every 4 blocks), not the column's own. The
 * router's depth (cave biomes) uses it: biomes are sampled in 4-block cells
 * and zoomed, so at the foot of a tall cliff a cell inside the cliff read the
 * open ground at its foot as 25+ blocks underground and gave it a cave biome,
 * dripstone caves' stone on the surface (badlands mesas, 2026-12-07).
 */
public final class SurfaceDensity extends ResonicDensity {
    private static final MapCodec<SurfaceDensity> MAP_CODEC = RecordCodecBuilder.mapCodec(i -> i.group(
        Codec.DOUBLE.optionalFieldOf("scale", 0.15).forGetter(d -> d.scale),
        Codec.DOUBLE.optionalFieldOf("bias", 0.0).forGetter(d -> d.bias),
        Codec.INT.optionalFieldOf("low_radius", 0).forGetter(d -> d.lowRadius)
    ).apply(i, (scale, bias, low) -> new SurfaceDensity(scale, bias, low, null)));
    public static final KeyDispatchDataCodec<SurfaceDensity> CODEC = KeyDispatchDataCodec.of(MAP_CODEC);

    private final double scale, bias;
    private final int lowRadius;

    private SurfaceDensity(double scale, double bias, int lowRadius, WorldModel model) {
        super(model);
        this.scale = scale;
        this.bias = bias;
        this.lowRadius = lowRadius;
    }

    @Override
    protected ResonicDensity bind(WorldModel model) {
        return new SurfaceDensity(scale, bias, lowRadius, model);
    }

    @Override
    public double compute(DensityFunction.FunctionContext ctx) {
        if (model == null) return 0;
        int x = ctx.blockX(), z = ctx.blockZ();
        int g = patch(model, x, z).groundY[index(x, z)];
        for (int dz = -lowRadius; dz <= lowRadius && lowRadius > 0; dz += 4) {
            for (int dx = -lowRadius; dx <= lowRadius; dx += 4) {
                int nx = x + dx, nz = z + dz;
                g = Math.min(g, model.chunk(nx >> 4, nz >> 4).groundY[index(nx, nz)]);
            }
        }
        return (g + bias + 0.5 - ctx.blockY()) * scale;
    }

    @Override
    public double minValue() {
        return -4100 * Math.abs(scale);
    }

    @Override
    public double maxValue() {
        return 4100 * Math.abs(scale);
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        return CODEC;
    }
}
