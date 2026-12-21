package dev.resonic.world.density;

import com.mojang.serialization.MapCodec;
import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import dev.resonic.world.Shield;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * resonic:shield — +1 for blocks that must stay solid under and beside water
 * (see {@link Shield}), -1 elsewhere. The router takes max(everything else,
 * shield), so noise caves cannot open a river bed, lake bed or bank, nor the
 * ground next to a river.
 */
public final class ShieldDensity extends ResonicDensity {
    public static final KeyDispatchDataCodec<ShieldDensity> CODEC =
        KeyDispatchDataCodec.of(MapCodec.unit(() -> new ShieldDensity(null)));

    private ShieldDensity(WorldModel model) {
        super(model);
    }

    @Override
    protected ResonicDensity bind(WorldModel model) {
        return new ShieldDensity(model);
    }

    @Override
    public double compute(DensityFunction.FunctionContext ctx) {
        if (model == null) return -1;
        int x = ctx.blockX(), z = ctx.blockZ(), y = ctx.blockY();
        ColumnPatch p = Shield.prepare(model, patch(model, x, z));
        int i = index(x, z);
        return Shield.protects(p, i, y) ? 1.0 : -1.0;
    }

    @Override
    public double minValue() {
        return -1;
    }

    @Override
    public double maxValue() {
        return 1;
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        return CODEC;
    }
}
