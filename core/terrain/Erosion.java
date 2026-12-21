package core.terrain;

import core.rivers.FlowField;
import core.rivers.FlowRouter;

/**
 * Fluvial erosion by the stream-power law, solved towards steady state.
 *
 * THE IDEA. In a landscape where uplift and river incision balance, the slope
 * of the ground along the flow path is
 *
 *       slope = KS * uplift / sqrt(discharge)
 *
 * (stream-power law with m/n = 0.5): steep where little water passes
 * (ridges, headwaters), gentle where a lot does (main valleys). So if we know
 * where water flows and how much, we can BUILD the terrain from the sea
 * upwards: height(node) = height(receiver) + distance * slope.
 *
 * Each iteration:
 *   1. route flow on the current terrain (FlowRouter), accumulate discharge;
 *   2. visit nodes downstream-first and move each towards
 *      height(receiver) + distance * slope, limited to SMAX (talus angle).
 * Flow paths rearrange between iterations as valleys deepen; about ten
 * iterations give stable dendritic drainage with realistic ridges.
 *
 * Because every node ends above its receiver, the result has no pits, and
 * rivers computed afterwards run in the valleys this solver cut. That is why
 * terrain and rivers agree: they are the same computation.
 *
 * References: Braun & Willett 2013 (implicit stream-power solver);
 * Cordonnier et al. 2016 (uplift-driven terrain generation).
 *
 * sqrt is used instead of pow(discharge, m) on purpose: sqrt is exactly
 * rounded by IEEE 754, so results are identical on every CPU.
 */
final class Erosion {
    private Erosion() {}

    /** Steepness coefficient: base blocks of rise per node step at uplift 1, discharge 1. */
    static final double KS = 27.0;
    /** Maximum rise per node step (16 base blocks horizontally), about 42 degrees. */
    static final double SMAX = 14.5;
    /** Minimum rise per node step, so rivers always have some fall. */
    static final double SMIN = 0.004;

    /**
     * @param h      in/out: node heights in base blocks; nodes < 0 are sea and are not modified
     * @param uplift per node
     * @param precip per node runoff weight (about 1), used for discharge
     * @param salt   routing perturbation salt, see FlowRouter.route; must equal the one used for the final routing
     */
    static void run(int n, float[] h, float[] uplift, float[] precip, int iterations, long salt) {
        run(n, h, uplift, precip, iterations, salt, 1.0, null, null, Long.MIN_VALUE, 0);
    }

    static void run(int n, float[] h, float[] uplift, float[] precip, int iterations, long salt, double step) {
        run(n, h, uplift, precip, iterations, salt, step, null, null, Long.MIN_VALUE, 0);
    }

    /**
     * As above on a coarser grid whose cells are `step` nodes wide (Continent's
     * macro erosion): with discharge counted in cells, KS gives the rise per
     * cell step unchanged; the hillside limits grow with the step.
     * fixed: nodes left as they are (a plate-world region's border ring);
     * noOutlet: see FlowRouter.route.
     */
    static void run(int n, float[] h, float[] uplift, float[] precip, int iterations, long salt, double step, boolean[] fixed, boolean[] noOutlet, long ox, long oz) {
        final double SMAX = Erosion.SMAX * step, SMIN = Erosion.SMIN * step;
        for (int it = 0; it < iterations; it++) {
            FlowField f = FlowRouter.route(n, n, h, salt, noOutlet, ox, oz);
            FlowRouter.accumulate(f, precip);
            // Early iterations move part of the way (keeps the large shape of
            // the initial terrain while drainage organises); the last ones go
            // all the way to the steady-state profile.
            double relax = it < iterations - 3 ? 0.6 : 1.0;
            for (int c : f.order) {
                if (fixed != null && fixed[c]) continue;
                int r = f.receiver[c];
                double hr = (r < 0 || f.isOcean(r)) ? 0.0 : h[r];
                double dist = (r >= 0 && r % n != c % n && r / n != c / n) ? Math.sqrt(2.0) : 1.0;
                double slope = KS * uplift[c] / Math.sqrt(f.discharge[c]);
                if (slope > SMAX) slope = SMAX;
                if (slope < SMIN) slope = SMIN;
                double target = hr + dist * slope;
                double cur = Math.max(h[c], f.filled[c]);
                double v = cur + (target - cur) * relax;
                double floor = hr + dist * SMIN;
                h[c] = (float) (v > floor ? v : floor);
            }
        }
    }
}
