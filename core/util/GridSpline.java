package core.util;

/**
 * Uniform cubic B-spline interpolation of values on a square node lattice.
 *
 * Why B-spline and not bilinear or Catmull-Rom:
 *  - bilinear leaves visible creases along node lines (16-64 blocks apart);
 *  - Catmull-Rom overshoots, creating pits and bumps that are not in the
 *    data, which near water means spurious ponds and leaking banks;
 *  - the B-spline is C2 smooth and never leaves the range of the 16 nodes it
 *    reads. It rounds off peaks slightly; detail noise puts sharpness back.
 */
public final class GridSpline {
    private GridSpline() {}

    public interface Nodes {
        /** Value at lattice node (i, j). Must be defined for every integer pair. */
        double get(int i, int j);
    }

    /** @param u,v position in node-index space: node (i, j) sits at exactly (i, j). */
    public static double sample(Nodes g, double u, double v) {
        int i = Noise.fastFloor(u), j = Noise.fastFloor(v);
        double fx = u - i, fz = v - j;
        double wx0 = w0(fx), wx1 = w1(fx), wx2 = w2(fx), wx3 = w3(fx);
        double r0 = wx0 * g.get(i - 1, j - 1) + wx1 * g.get(i, j - 1) + wx2 * g.get(i + 1, j - 1) + wx3 * g.get(i + 2, j - 1);
        double r1 = wx0 * g.get(i - 1, j) + wx1 * g.get(i, j) + wx2 * g.get(i + 1, j) + wx3 * g.get(i + 2, j);
        double r2 = wx0 * g.get(i - 1, j + 1) + wx1 * g.get(i, j + 1) + wx2 * g.get(i + 1, j + 1) + wx3 * g.get(i + 2, j + 1);
        double r3 = wx0 * g.get(i - 1, j + 2) + wx1 * g.get(i, j + 2) + wx2 * g.get(i + 1, j + 2) + wx3 * g.get(i + 2, j + 2);
        return w0(fz) * r0 + w1(fz) * r1 + w2(fz) * r2 + w3(fz) * r3;
    }

    /**
     * As sample, plus the gradient: out[0] value, out[1] d/du, out[2] d/dv
     * (per node step). Same 16 nodes, so it costs about one sample.
     */
    public static void sampleGrad(Nodes g, double u, double v, double[] out) {
        int i = Noise.fastFloor(u), j = Noise.fastFloor(v);
        double fx = u - i, fz = v - j;
        double[] wx = {w0(fx), w1(fx), w2(fx), w3(fx)}, dx = {d0(fx), d1(fx), d2(fx), d3(fx)};
        double[] wz = {w0(fz), w1(fz), w2(fz), w3(fz)}, dz = {d0(fz), d1(fz), d2(fz), d3(fz)};
        double val = 0, gu = 0, gv = 0;
        for (int b = 0; b < 4; b++) {
            double row = 0, rowD = 0;
            for (int a = 0; a < 4; a++) {
                double n = g.get(i - 1 + a, j - 1 + b);
                row += wx[a] * n;
                rowD += dx[a] * n;
            }
            val += wz[b] * row;
            gu += wz[b] * rowD;
            gv += dz[b] * row;
        }
        out[0] = val;
        out[1] = gu;
        out[2] = gv;
    }

    // Derivatives of the weights below.
    private static double d0(double f) { double a = 1 - f; return -a * a / 2.0; }
    private static double d1(double f) { return (3 * f * f - 4 * f) / 2.0; }
    private static double d2(double f) { return (-3 * f * f + 2 * f + 1) / 2.0; }
    private static double d3(double f) { return f * f / 2.0; }

    private static double w0(double f) { double a = 1 - f; return a * a * a / 6.0; }
    private static double w1(double f) { return (3 * f * f * f - 6 * f * f + 4) / 6.0; }
    private static double w2(double f) { return (-3 * f * f * f + 3 * f * f + 3 * f + 1) / 6.0; }
    private static double w3(double f) { return f * f * f / 6.0; }
}
