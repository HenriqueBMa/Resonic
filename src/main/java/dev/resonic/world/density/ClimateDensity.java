package dev.resonic.world.density;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import core.terrain.WorldModel;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * resonic:climate — values for vanilla's climate router slots, in vanilla's
 * conventions. BIOMES COME FROM THESE: the biome source looks them up in the
 * biome table (see ResonicBiomeSource and WorldModel.climate). F3, the spawn
 * search and the aquifer's deep-dark test read them too.
 * JSON: {"type":"resonic:climate","parameter":"temperature|vegetation|continents|erosion|ridges"}
 */
public final class ClimateDensity extends ResonicDensity {
    public static final KeyDispatchDataCodec<ClimateDensity> CODEC = KeyDispatchDataCodec.of(
        Codec.STRING.fieldOf("parameter").xmap(p -> new ClimateDensity(p, null), d -> d.parameter));

    private final String parameter;
    private final int which;

    private ClimateDensity(String parameter, WorldModel model) {
        super(model);
        this.parameter = parameter;
        this.which = switch (parameter) {
            case "temperature" -> 0;
            case "vegetation" -> 1;
            case "continents" -> 2;
            case "erosion" -> 3;
            default -> 4; // ridges
        };
    }

    @Override
    protected ResonicDensity bind(WorldModel model) {
        return new ClimateDensity(parameter, model);
    }

    /**
     * Per-thread cache of column samples. Biome filling asks for the same 16
     * columns of a chunk (4-block grid) at every height and for all five
     * parameters, so a small direct-mapped table removes nearly all repeats.
     */
    private static final class Memo {
        static final int SIZE = 64;
        final WorldModel[] model = new WorldModel[SIZE];
        final int[] x = new int[SIZE], z = new int[SIZE];
        final WorldModel.ClimateSample[] sample = new WorldModel.ClimateSample[SIZE];
    }

    private static final ThreadLocal<Memo> MEMO = ThreadLocal.withInitial(Memo::new);

    @Override
    public double compute(DensityFunction.FunctionContext ctx) {
        if (model == null) return 0;
        int x = ctx.blockX(), z = ctx.blockZ();
        Memo m = MEMO.get();
        int slot = (((x >> 2) & 7) << 3) | ((z >> 2) & 7);
        WorldModel.ClimateSample s = m.sample[slot];
        if (s == null || m.x[slot] != x || m.z[slot] != z || m.model[slot] != model) {
            s = model.gameClimate(x, z);   // mesa tops badlands (WorldModel.gameClimate)
            m.sample[slot] = s;
            m.x[slot] = x;
            m.z[slot] = z;
            m.model[slot] = model;
        }
        return offBorder(switch (which) {
            case 0 -> s.temperature;
            case 1 -> model.humidityAt(s, ctx.blockY());           // bent underground for cave biomes
            case 2 -> model.continentalnessAt(s, ctx.blockY());
            case 3 -> s.erosion;
            default -> s.weirdness;
        });
    }

    /**
     * Keeps a value off the borders of the biome table. Minecraft truncates
     * climate values to 1/10000 before the lookup, and a value that lands
     * exactly on a border between two table entries is a tie, which its
     * lookup breaks by whatever it found last on that thread: the same spot
     * could then get different biomes in different runs. Table borders are
     * multiples of 0.005 (vanilla: 0.2, -0.45, 0.03 ...); snapping every value
     * to the middle between two such multiples (a change of at most 0.0025,
     * invisible in biome placement) means no value is ever on one.
     */
    static double offBorder(double v) {
        return (Math.floor(v * 200.0) + 0.5) / 200.0;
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
