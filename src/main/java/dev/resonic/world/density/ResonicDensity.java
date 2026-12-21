package dev.resonic.world.density;

import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import dev.resonic.world.ResonicBinding;
import dev.resonic.world.WorldModels;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * Base of all Resonic density functions. An instance decoded from JSON is
 * UNBOUND (model == null) and returns 0. RandomState binds it: see mapAll.
 *
 * compute() runs for every block of every chunk on several threads. Keep it
 * to a thread-local lookup plus array reads: no allocation, no maps, no locks.
 */
public abstract class ResonicDensity implements DensityFunction.SimpleFunction {
    protected final WorldModel model;

    protected ResonicDensity(WorldModel model) {
        this.model = model;
    }

    public WorldModel model() {
        return model;
    }

    /** A copy of this function bound to the given model. */
    protected abstract ResonicDensity bind(WorldModel model);

    @Override
    public DensityFunction mapAll(DensityFunction.Visitor visitor) {
        // Inside RandomState.create a binding is present: bind once. Later
        // mapAll calls (NoiseChunk wrapping its caches) find none and must
        // keep the bound instance as it is.
        ResonicBinding b = ResonicBinding.current();
        if (model == null && b != null) return visitor.apply(bind(WorldModels.get(b.seed(), b.minY(), b.height())));
        return visitor.apply(this);
    }

    // ---- per-thread memo of the last chunk's columns ---------------------------

    private static final class Memo {
        WorldModel model;
        int cx, cz;
        ColumnPatch patch;
    }

    private static final ThreadLocal<Memo> MEMO = ThreadLocal.withInitial(Memo::new);

    /** Columns of the chunk containing block (x, z). */
    public static ColumnPatch patch(WorldModel model, int x, int z) {
        int cx = x >> 4, cz = z >> 4;
        Memo m = MEMO.get();
        if (m.patch == null || m.cx != cx || m.cz != cz || m.model != model) {
            m.patch = model.chunk(cx, cz);
            m.cx = cx;
            m.cz = cz;
            m.model = model;
        }
        return m.patch;
    }

    public static int index(int x, int z) {
        return ((z & 15) << 4) | (x & 15);
    }
}
