package core.rivers;

/**
 * The terrain as it would be WITHOUT rivers and lakes, sampled at block
 * resolution. Implemented by core.terrain.TerrainSampler; the river demo has
 * its own small implementation.
 *
 * Must be a pure function of (x, z): no caches that change results, no
 * dependence on call order. Coordinates are world block coordinates (the
 * rasterizer passes column centres, x + 0.5).
 */
public interface TerrainSource {
    int BASE = 0, DETAIL = 1, RUGGEDNESS = 2;

    /**
     * Fills out[BASE]       smooth large-scale elevation, blocks relative to sea level (negative = sea floor);
     *       out[DETAIL]     small-scale relief to add on top, roughly zero-mean, in blocks. Kept separate
     *                       so the rasterizer can fade it out near water: noise right next to a river is
     *                       what makes banks leak;
     *       out[RUGGEDNESS] 0..1, scales 3D overhang noise in the mod.
     * One call instead of three so implementations can share the expensive interpolation.
     */
    void sample(double x, double z, double[] out);

    /**
     * Wave-cut notch at (x, z): the height (blocks above sea level) up to which
     * the rock is hollowed from sea level, 0 for none. The rasterizer cuts it
     * as a grotto (ColumnPatch.grottoLoY), under the same roof and dryness
     * rules. core.terrain.Coast.notch; none by default.
     */
    default double notch(double x, double z) {
        return 0;
    }

    /** The level (blocks relative to sea level) of a notch's lowest hollow block at (x, z): under the sea, so it floods. */
    default int notchFloor(double x, double z) {
        return -1;
    }

    /**
     * How much world (x, z) is a river delta's land (core.terrain.Deltas), 0 .. 1,
     * blended between the nodes: low land meant to stay land.
     */
    default double deltaLand(double x, double z) {
        return 0;
    }}
