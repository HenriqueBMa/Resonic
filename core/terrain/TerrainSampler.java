package core.terrain;

import core.rivers.TerrainSource;
import core.util.Noise;

/**
 * Block-resolution terrain of one region, before rivers and lakes:
 *   base   = cubic B-spline through the region's node heights;
 *   detail = noise whose amplitude follows the local relief of the node grid.
 *
 * Detail exists because nodes are 16*xzScale blocks apart: everything smaller
 * has to be synthesised. Its amplitude is tied to how much neighbouring nodes
 * differ, so plains stay calm and mountain flanks get crags and gullies.
 * Octaves start at 3 node spacings and halve down to about 6 blocks, so a
 * larger xz scale automatically gets more octaves.
 *
 * Noise coordinates are GLOBAL (world position / cell), and sea nodes have
 * relief 0, so the function is continuous and bit-identical across region
 * borders.
 */
public final class TerrainSampler implements TerrainSource {
    private final Region r;
    private final int octaves;
    private final double ys, detailScale;

    TerrainSampler(Region r) {
        this.r = r;
        this.ys = r.settings.yScale;
        this.detailScale = r.settings.detail;
        int o = 0;
        for (double wavelength = 3.0 * r.cell; wavelength >= 6.0 && o < 8; wavelength *= 0.5) o++;
        this.octaves = Math.max(2, o);
    }

    @Override
    public void sample(double x, double z, double[] out) {
        double u = r.toU(x), v = r.toV(z);
        double base = r.smoothHeight(u, v);
        double rel = r.bilinear(r.relief, u, v, 0f) / ys;      // base blocks per node step
        double rug = Noise.clamp(rel / 9.0, 0, 1);

        double amp = detailScale * ys * (0.7 + 0.42 * rel);
        // Calm the detail right at sea level so beaches and coasts are clean.
        amp *= 0.3 + 0.7 * Noise.smoothstep(0.5, 6.0 * ys, Math.abs(base));
        if (base < 0) amp *= 0.5;

        double gx = x / r.cell, gz = z / r.cell;               // global node coordinates
        double f = Noise.fbm(r.seed + 51, gx / 3.0, gz / 3.0, octaves);
        double detail = (1.0 - rug) * f;
        if (rug > 0) {
            double ridge = Noise.ridged(r.seed + 52, gx / 3.6, gz / 3.6, octaves) - 0.45;
            detail += rug * (0.6 * f + 0.9 * ridge);
        }
        // Slow rolling for lowlands, which erosion leaves very smooth.
        double roll = 1.6 * ys * (1.0 - rug) * Noise.simplex(r.seed + 53, gx / 9.0, gz / 9.0);

        out[BASE] = base;
        out[DETAIL] = amp * detail + (base > 0 ? roll * Noise.smoothstep(0.5, 6.0 * ys, base) : 0);
        out[RUGGEDNESS] = rug;
    }

    @Override
    public double notch(double x, double z) {
        return r.coast == null ? 0 : r.coast.notch(r.toU(x), r.toV(z));
    }

    @Override
    public int notchFloor(double x, double z) {
        return r.coast == null ? Coast.notchFloor(r.seed, x, z) : r.coast.notchFloor(r.toU(x), r.toV(z));
    }

    @Override
    public double deltaLand(double x, double z) {
        return r.deltaShare(r.toU(x), r.toV(z));
    }}
