package core.terrain;

import core.rivers.RiverNetwork;
import core.util.Hash;
import core.util.Noise;

/**
 * What would shape a delta at a river mouth: how river-, wave- and
 * tide-dominated it is (the user, 2026-11-21: deltas' shapes depend on
 * "how wave, river or tide dominated they are"; the Galloway triangle).
 * Only scored for now (ParamMap's Deltas layers); no delta is built yet.
 *
 * Three raw strengths, 0 .. 1 each, then their shares of the sum:
 *  - RIVER: the sediment the river brings: a regional sediment load (noise)
 *    and, for RIVER_SIZE_W, the water at the mouth in creeks
 *    (widthDischarge) on a log scale (RIVER_LO creeks 0, RIVER_HI creeks 1).
 *    Sediment builds land out into the sea.
 *  - WAVES: how open the sea is in front of the mouth (the mean fetch over
 *    the half circle facing out, FETCH_RAYS rays up to FETCH_MAX nodes; a
 *    ray leaving the region counts as open: the border is deep sea), plus
 *    the wind blowing onshore times how far it crosses open water first.
 *    Waves spread sediment along the shore into smooth fronts and beaches.
 *  - TIDES: a regional tidal range (noise over about TIDE_WAVE nodes),
 *    raised where the mouth lies sheltered in a bay (1 - the openness above):
 *    gulfs and funnels amplify tides, which cut channels and islands along
 *    the flow and leave mudflats.
 * Mouths on cliff coasts (cliff character from CLIFF_MIN) get no delta.
 */
public final class DeltaScore {
    /** Raw strengths, 0 .. 1. */
    public final double river, wave, tide;
    /** Shares of their sum (0 .. 1, summing to 1). */
    public final double riverShare, waveShare, tideShare;
    /** Creeks' worth of water at the mouth, and whether it reaches the sea on a cliff coast. */
    public final double creeks;
    public final boolean cliff;

    /*
     * Calibrated on seed 3 (region 0 0, 21 mouths from 5 creeks): at first
     * (river up to 300 creeks, openness over the whole half circle, tides
     * 0.4 + 0.9 x shelter times a 0.5 .. 1 range) none came out river- or
     * wave-dominated: the rays along the shore hit land at once, so every
     * mouth looked sheltered, and tides never fell below 0.2.
     */
    static final double RIVER_LO = 2, RIVER_HI = 120;
    /** Openness: FETCH_RAYS rays over FETCH_SPREAD either side of straight out (radians, 60 degrees). */
    static final int FETCH_RAYS = 7;
    static final double FETCH_SPREAD = Math.toRadians(60);
    static final double FETCH_MAX = 160, TIDE_WAVE = 300, CLIFF_MIN = 0.5;
    /** Kinds (dominant share at least DOMINANT, else mixed), as ParamMap shows them. */
    public static final int NONE = 0, RIVER = 1, WAVE = 2, TIDE = 3, MIXED = 4, CLIFF = 5;
    static final double DOMINANT = 0.5;
    /** Tides: the regional range is the noise mapped from TIDE_RANGE_0 (none) to _1 (full); strength = range x (TIDE_OPEN + TIDE_SHELTER x shelter). */
    static final double TIDE_RANGE_0 = -0.7, TIDE_RANGE_1 = 0.5, TIDE_OPEN = 0.38, TIDE_SHELTER = 0.8;
    /** Shares are of the strengths to a power between these, per mouth (see score). */
    static final double SHARE_POWER_0 = 1.0, SHARE_POWER_1 = 4.0;
    /** River strength: RIVER_SIZE_W by its size, the rest by the regional sediment load (noise over SEDIMENT_WAVE nodes). */
    static final double RIVER_SIZE_W = 0.3, SEDIMENT_WAVE = 260;

    private DeltaScore(double river, double wave, double tide, double creeks, boolean cliff, double power) {
        this.river = river;
        this.wave = wave;
        this.tide = tide;
        // Shares of the strengths raised to SHARE_POWER: the strongest force
        // takes more (the user: shares were "at max 0.73, make it easier for
        // extreme combinations to happen ... at least 1 0.9 or more of any
        // of them" per continent; plain shares of the sum before).
        double r = Math.pow(river, power), w = Math.pow(wave, power), t = Math.pow(tide, power);
        double sum = r + w + t;
        this.riverShare = sum > 1e-12 ? r / sum : 1.0 / 3;
        this.waveShare = sum > 1e-12 ? w / sum : 1.0 / 3;
        this.tideShare = sum > 1e-12 ? t / sum : 1.0 / 3;
        this.creeks = creeks;
        this.cliff = cliff;
    }

    /** RIVER, WAVE, TIDE or MIXED (CLIFF on a cliff coast). */
    public int kind() {
        if (cliff) return CLIFF;
        if (riverShare >= DOMINANT) return RIVER;
        if (waveShare >= DOMINANT) return WAVE;
        if (tideShare >= DOMINANT) return TIDE;
        return MIXED;
    }

    /** The scores of a mouth of region r (as built: its network and coast). */
    public static DeltaScore of(Region r, Coast.Mouth m) {
        RiverNetwork net = r.net;
        double u = (m.x() - r.originX) / r.cell - 0.5, v = (m.z() - r.originZ) / r.cell - 0.5;
        int i = (int) Math.floor(u + 0.5), j = (int) Math.floor(v + 0.5);
        boolean cliff = r.coast != null && i >= 0 && j >= 0 && i < r.n && j < r.n && r.coast.cliff[j * r.n + i] >= CLIFF_MIN;
        return score(r.seed, r.rx, r.rz, r.n, k -> net.flow.isOcean(r.netIndex(k % r.n, k / r.n)), u, v, m.dirX(), m.dirZ(), m.discharge() / net.widthDischarge, cliff);
    }

    /**
     * The scores of a mouth at node position (u, v) of region (rx, rz) (n x n
     * nodes, ocean telling sea nodes), flowing out along unit (dirX, dirZ),
     * carrying `creeks` creeks' worth of water. Also used while the region is
     * generated (Deltas), before its network exists.
     */
    static DeltaScore score(long seed, int rx, int rz, int n, java.util.function.IntPredicate ocean, double u, double v,
                            double dirX, double dirZ, double creeks, boolean cliff) {
        double gx = (double) rx * n + u, gz = (double) rz * n + v;
        // River: how much sediment it brings, by a regional sediment load
        // (noise over SEDIMENT_WAVE nodes: soft, eroding catchments or not)
        // and only partly (RIVER_SIZE_W) by its size. By size alone, every big
        // river came out river-dominated: no huge wave delta like the Nile, no
        // huge tide delta like the Amazon (the user: "we cant get a huge wave
        // dominated delta cause those turn into river dominated").
        double size = Noise.clamp(Math.log(Math.max(creeks, 1e-9) / RIVER_LO) / Math.log(RIVER_HI / RIVER_LO), 0, 1);
        double sediment = Noise.smoothstep(-0.6, 0.6, Noise.simplex(seed ^ 0x5345444DL, gx / SEDIMENT_WAVE, gz / SEDIMENT_WAVE));
        double river = Noise.clamp(RIVER_SIZE_W * size + (1 - RIVER_SIZE_W) * sediment, 0, 1);
        // Openness: mean fetch over FETCH_SPREAD either side of straight out.
        double open = 0;
        double ang0 = Math.atan2(dirZ, dirX);
        for (int k = 0; k < FETCH_RAYS; k++) {
            double a = ang0 - FETCH_SPREAD + 2 * FETCH_SPREAD * k / (FETCH_RAYS - 1);
            open += fetch(n, ocean, u, v, Math.cos(a), Math.sin(a));
        }
        open /= FETCH_RAYS * FETCH_MAX;
        // Wind: blowing onshore (towards the land, against the outflow), over open water.
        double wa = RegionLayout.windAngle(seed, rx, rz), wx = Math.cos(wa), wz = Math.sin(wa);
        double onshore = Math.max(0, -(wx * dirX + wz * dirZ));
        double windFetch = fetch(n, ocean, u, v, -wx, -wz) / FETCH_MAX;
        double wave = Noise.clamp(0.6 * open + 0.6 * onshore * windFetch, 0, 1);
        // Tides: regional range, raised in sheltered bays.
        // (range over -0.6 .. 0.6 and 0.3 + 0.8 x shelter until the user:
        // "tide deltas are a bit too rare ... make them a bit easier": more of
        // the world has a large tidal range, and open coasts get more tide.)
        double range = Noise.smoothstep(TIDE_RANGE_0, TIDE_RANGE_1, Noise.simplex(seed ^ 0x54494445L, gx / TIDE_WAVE, gz / TIDE_WAVE));
        double tide = Noise.clamp(range * (TIDE_OPEN + TIDE_SHELTER * (1 - open)), 0, 1);
        // How sharply the strongest force takes over: per mouth, from
        // SHARE_POWER_0 (shares of the plain strengths: mixed deltas, like the
        // Nile's waves and river or the Amazon's tides and river) to
        // SHARE_POWER_1 (one force all but alone). One power for all (2.5)
        // made nearly every delta pure (the user: "I really want combinations
        // to be possible").
        double power = SHARE_POWER_0 + (SHARE_POWER_1 - SHARE_POWER_0) * Hash.unit(Hash.of(seed ^ 0x53484152L, Math.round(gx * 4), Math.round(gz * 4)));
        return new DeltaScore(river, wave, tide, creeks, cliff, power);
    }

    /** Nodes of sea from (u, v) in direction (dx, dz) until land, up to FETCH_MAX; leaving the region counts as open sea. */
    static double fetch(int n, java.util.function.IntPredicate ocean, double u, double v, double dx, double dz) {
        for (int s = 1; s <= FETCH_MAX; s++) {
            int i = (int) Math.floor(u + dx * s + 0.5), j = (int) Math.floor(v + dz * s + 0.5);
            if (i < 0 || j < 0 || i >= n || j >= n) return FETCH_MAX;
            if (!ocean.test(j * n + i)) return s - 1;
        }
        return FETCH_MAX;
    }
}
