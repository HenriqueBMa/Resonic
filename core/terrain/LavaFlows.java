package core.terrain;

import core.rivers.ColumnPatch;
import core.util.Hash;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lava of active volcanoes (plate worlds; TECTONICS-PLAN.md step 5): a lava
 * lake in the crater and 1 to 3 flows down the flanks, block by block.
 *
 * Crater lake: from the crater's middle the ground is followed down to its
 * lowest column, and the hollow there is filled with lava to the highest
 * level (up to 3 blocks) at which it stays inside (no more than
 * CRATER_MAX columns). A lake of water there becomes lava at its level.
 *
 * Flows: each leaves the rim (the first) or a vent on the flank at an angle
 * of its own and walks down the ground, column by column: to the lowest of
 * the 8 neighbours, with a little noise and a little momentum, flat steps
 * allowed (at most MAX_FLAT in a row), never back towards the summit. It
 * ends after its length (FLOW_MIN .. FLOW_MAX blocks, about 300: the user's
 * "about 200m from the volcano", then 300), at water (the front turns to obsidian),
 * or in a hollow it cannot leave, which fills as a small lava pond. Along
 * its length it cools: an open channel near the vent (lava between levees),
 * a crust of magma further on, and a ridge of basalt at the front.
 *
 * Safety: lava stays only where it is contained, every neighbour solid to
 * its level or lava at the same level (open channels on a slope therefore
 * become a chain of flat pools between dams of crust); never within
 * WATER_CLEAR columns of water; a margin of bare volcanic rock round it
 * (no soil, no plants, nothing to burn); the cave lid kept LID_DEPTH blocks
 * under it so caves cannot drain it.
 *
 * Everything is traced on the raw rasterized ground (WorldModel.rawChunk,
 * the same for every chunk order), once per volcano, and cached.
 */
public final class LavaFlows {
    static final int FLOW_MIN = 240, FLOW_MAX = 360;   // 160 .. 240 until 2026-12-05 (the user: "u can let lava flow go 300m rather than 200")
    /** How far (blocks) lava can reach past a volcano's own reach. */
    /** Old (cooled) basalt flows of young volcanoes: longest, blocks. */
    static final int OLD_MAX = 700;
    static final int REACH_BLOCKS = OLD_MAX + 40 + 45;   // (+ the spread into water, intoWater)
    static final int MAX_FLAT = 120;
    /** A stream climbs out of a dip up to this many blocks over the lowest ground it reached; a dip's pool is at most POOL_DEEP deep. */
    static final int CLIMB = 3, POOL_DEEP = 5;
    /** Flow width: volcano size (sqrt(height x radius), blocks) per step of width, and the widest (times a cone's 1.5 .. 4 half-width). */
    static final double FLOW_SIZE_UNIT = 110, FLOW_WIDE_MAX = 3;
    static final int CRATER_MAX = 16000, POND_MAX = 80;
    // MARGIN 5 until 2026-12-03: with the wider flows, tree tops from past it reached within 3 blocks of the lava.
    static final int WATER_CLEAR = 2, MARGIN = 7, LID_DEPTH = 8;
    /** Burnt ground (gravel, coarse dirt) this far round lava streams (they had MARGIN of basalt until 2026-12-04); up to twice as far in places (burnReach). */
    static final int ASH_R = 5;
    /** The farthest burnReach ever reaches, blocks. */
    public static final int BURN_MAX = 2 * ASH_R + 3;

    /**
     * How far (blocks) lava burns the land round it at column (x, z) (the user,
     * 2026-12-04: "edges of burnt vegetation must also be made at varying
     * distances, in some places u burn as u do now, in orders it burns twice
     * as deep, also make the transition here less smooth"): ASH_R in some
     * patches, 2 x ASH_R in others (patches about 40-80 blocks across, blending
     * over a few blocks), a wavy edge (+- about 1.5, 6-block waves) and a
     * speckle of single columns (+- 1.5), so the burnt edge is torn and
     * patchy, not a line. Never under 3. Read where it is burnt, for the
     * ground here and for the trees and plants (ResonicChunkGenerator.lavaFireBreak).
     */
    public static double burnReach(long seed, int x, int z) {
        double t = core.util.Noise.smoothstep(-0.2, 0.2, core.util.Noise.fbm(seed ^ 0x4255524EL, x / 45.0, z / 45.0, 2));
        double edge = 2.2 * core.util.Noise.fbm(seed ^ 0x45444745L, x / 6.0, z / 6.0, 2);
        double speck = 3.0 * (Hash.unit(Hash.of(seed ^ 0x53504B4CL, x, z)) - 0.5);
        return Math.max(3, Math.min(BURN_MAX, ASH_R * (1 + t) + edge + speck));
    }
    /** Lava to magma crust to basalt ridge: each change spread over this many blocks along the stream. */
    static final double COOL_BLEND = 5;
    /** Share of a flow's length that is open lava, then magma crust; the rest is a basalt ridge. */
    static final double OPEN = 0.6, CRUST = 0.85;
    /** Widest bank round a stream's lava (blocks past its core; BANK_MAGMA by the crust). */
    static final double BANK_MAX = 3.2, BANK_MAGMA = 2.2, BANK_MIN = 1.2;

    /** Bank width at column (x, z) of a stream at stage f (as trace has it): BANK_MIN .. BANK_MAX by open lava, .. BANK_MAGMA by the crust, BANK_MIN past it. */
    private double bank(int x, int z, double f) {
        double top = f < OPEN ? BANK_MAX : f < CRUST ? BANK_MAGMA : BANK_MIN;
        if (top <= BANK_MIN) return BANK_MIN;
        double u = core.util.Noise.fbm(m.seed ^ 0x42414E4BL, x / 9.0, z / 9.0, 2) + 0.35 * core.util.Noise.fbm(m.seed ^ 0x42414E4CL, x / 3.0, z / 3.0, 1);
        double w = Math.max(0, Math.min(1, 0.45 + 1.1 * u));
        return BANK_MIN + (top - BANK_MIN) * w;
    }

    static final int PRI_MARGIN = 0, PRI_LOW = 1, PRI_MID = 2, PRI_LAVA = 3, PRI_POND = 4, PRI_OBSIDIAN = 5;

    /** Share of active craters full to the brim and pouring a stream out; the rest are filled part way. */
    // 0.5 until the user, 2026-12-04: "make active volcanoes overflow 80% of the time".
    static final double OVERFLOW_SHARE = 0.8;
    /**
     * Flank vents (the user, 2026-12-04: "bring back rivers of lava starting not
     * from the top"; they were taken out on 2026-12-03 when streams were to come
     * only from overflowing craters): every active volcano has 0 to FLANK_MAX
     * streams from vents on its flank, between FLANK_RR_0 and FLANK_RR_1 of its
     * radius (a cone of a field: at its foot, FLANK_CONE_RR), overflowing or not.
     */
    static final int FLANK_MAX = 4;
    /** Half-width (blocks, times the volcano's size factor) where the rim's stream leaves. */
    static final double RIM_HALF = 2.8;
    static final double FLANK_RR_0 = 0.18, FLANK_RR_1 = 0.4, FLANK_CONE_RR = 0.95;
    /** Columns the search for a crater's lowest rim point may visit. */
    static final int SPILL_MAX = 60000;

    /**
     * One painted column: new ground, rock, lava: top (NO_WATER none), top of
     * the sources under it (pool) and the Minecraft level of a flowing top
     * (flow, when pool < lava), as in ColumnPatch.
     */
    static final class Cell {
        short g, lava = ColumnPatch.NO_WATER, pool = ColumnPatch.NO_WATER;
        byte flow;
        byte rock, pri;
        /** Was water (a crater lake) that becomes lava. */
        boolean convert;
        /** ColumnPatch.PIPE_ code: the conduit under the crater. */
        byte pipe;
        /** ColumnPatch.noSnow: all of an active volcano's lava work, not the old, long-cooled flows. */
        boolean warm = true;
        /** ColumnPatch.lavaMark bits: LAVA_BED (its rock under water: intoWater), CHAR_TREES (a stream's basalt tail). */
        byte mark;
        /** A stream's cooled tail: how much of the burnt margin it still has round it, 1 where the crust ended .. 0 at its end (1 block); -1 none. */
        float ashFade = -1;
    }

    /** One volcano's lava: its columns, and their bounds (blocks). */
    static final class Lava {
        final Map<Long, Cell> cells = new HashMap<>();
        /** Lava tunnels from the flank vents to the conduit: column -> {lowest, highest} y of their lava (tunnel). */
        /** With the magma chambers; up to three spans per column (ColumnPatch.tunnelSpans, addSpan). */
        final Map<Long, short[]> tunnels = new HashMap<>();
        int x0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
        int lavaColumns, flows, ponds, craterLake;
        /** The crater is full to its rim's lowest point and a stream pours out. */
        boolean overflows;
        /** The crater's magma (Volcano.rockAt) is kept only up to brim + MAGMA_ABOVE within magmaR blocks of (mx, mz); above it, wallRock. */
        int brim = Integer.MIN_VALUE, mx, mz;
        double magmaR;
        byte wallRock;
    }

    /**
     * The crater's magma reaches this many blocks over its lava lake, no higher
     * (the user, 2026-12-04, seed 1570472802633882531 at 15389 10746: "the
     * magma/blackstone layer of an active volcano is too sloped ... almost 100
     * meter difference, there is no way magma could've gotten up there":
     * Volcano.rockAt paints the inner 0.8 of the crater whatever its height, up
     * the walls of a deep crater over a low lake).
     */
    static final int MAGMA_ABOVE = 4;

    private final WorldModel m;
    private final double ox, oz, cell;
    private final ConcurrentHashMap<Long, Lava> cache = new ConcurrentHashMap<>();

    LavaFlows(WorldModel m) {
        this.m = m;
        this.cell = m.settings.cellSize();
        this.ox = Region.originOfX(0, m.settings);
        this.oz = Region.originOfZ(0, m.settings);
    }

    static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    // ---- raw ground -------------------------------------------------------

    /**
     * The ground lava is traced over: with the dunes and mesas (WorldModel.shapedChunk), so active streams go
     * round dunes or over them; old flows (OLD_GROUND, while build traces them) on the ground under the dunes,
     * which then cover them (apply; the user, 2026-12-20: inactive flows should "be covered by the dunes").
     */
    private ColumnPatch raw(int x, int z) {
        return OLD_GROUND.get() ? m.rawChunk(x >> 4, z >> 4) : m.shapedChunk(x >> 4, z >> 4);
    }

    /** True while build traces the old flows (per thread: volcanoes are built in parallel). */
    private static final ThreadLocal<Boolean> OLD_GROUND = ThreadLocal.withInitial(() -> false);

    private int g(int x, int z) {
        return raw(x, z).groundY[((z & 15) << 4) | (x & 15)];
    }

    private boolean wet(int x, int z) {
        return raw(x, z).hasWater(((z & 15) << 4) | (x & 15));
    }

    // ---- per chunk ----------------------------------------------------------

    /** Active volcanoes whose lava may reach chunk patch p, in a fixed order. */
    List<Volcanoes.Volcano> activeNear(ColumnPatch p) {
        PlateWorld pw = PlateWorld.of(m.seed, m.settings);
        double ext = REACH_BLOCKS / cell;
        double gx0 = (p.x0 - ox) / cell - ext, gz0 = (p.z0 - oz) / cell - ext;
        double gx1 = (p.x0 + p.w - ox) / cell + ext, gz1 = (p.z0 + p.h - oz) / cell + ext;
        List<Volcanoes.Volcano> out = new ArrayList<>();
        for (Volcanoes.Volcano v : pw.volcanoes.near(gx0, gz0, gx1, gz1)) if ((v.active && v.kind != Volcanoes.CALDERA) || oldFlows(v) > 0) out.add(v);
        out.sort((a, b) -> Long.compare(a.h, b.h));
        return out;
    }

    /** Lays the lava of active volcanoes nearby into chunk patch p (after Volcanoes.Field.surface and the cave lid). */
    void apply(ColumnPatch p) {
        List<Volcanoes.Volcano> vs = activeNear(p);
        for (Volcanoes.Volcano v : vs) {
            Lava l = of(v);
            if (l.brim != Integer.MIN_VALUE) {
                int r = (int) Math.ceil(l.magmaR);
                if (l.mx + r >= p.x0 && l.mx - r < p.x0 + p.w && l.mz + r >= p.z0 && l.mz - r < p.z0 + p.h) {
                    for (int k = 0; k < p.w * p.h; k++) {
                        if (p.rock[k] != ColumnPatch.ROCK_MAGMA || p.groundY[k] <= l.brim + MAGMA_ABOVE) continue;
                        int x = p.x0 + k % p.w, z = p.z0 + k / p.w;
                        if (Math.hypot(x + 0.5 - l.mx, z + 0.5 - l.mz) <= l.magmaR) { p.rock[k] = l.wallRock; p.rockMix[k] = 0; }
                    }
                }
            }
            if (l.x1 < p.x0 || l.x0 >= p.x0 + p.w || l.z1 < p.z0 || l.z0 >= p.z0 + p.h) continue;
            for (int k = 0; k < p.w * p.h; k++) {
                int x = p.x0 + k % p.w, z = p.z0 + k / p.w;
                short[] t = l.tunnels.get(key(x, z));
                if (t != null) {
                    short[] s = p.hasTunnel(k) ? p.tunnelSpans(k) : ColumnPatch.noSpans();
                    for (int j = 0; j < t.length; j += 2) if (t[j] != ColumnPatch.NO_WATER) ColumnPatch.addSpan(s, t[j], t[j + 1]);
                    p.setTunnelSpans(k, s);
                    p.capY[k] = (short) Math.min(p.capY[k], s[0] - LID_DEPTH);
                }
                Cell c = l.cells.get(key(x, z));
                if (c == null) continue;
                if (!c.warm && !p.hasWater(k) && p.groundY[k] > c.g) continue;   // an old flow under a dune (raw)
                if (c.pipe != 0) p.pipe[k] = c.pipe;
                if (c.pipe == ColumnPatch.PIPE_LAVA) p.flags[k] &= (byte) ~ColumnPatch.SEALED;   // its bed is the conduit's lava now
                if (p.hasWater(k) && !c.convert) {
                    if ((c.mark & ColumnPatch.LAVA_BED) == 0) continue;
                    // A flow's rock spread into the water (intoWater): the bed rises, the water stays over it.
                    int wtop = p.poolY[k] != ColumnPatch.NO_WATER ? Math.min(p.waterY[k], p.poolY[k]) : p.waterY[k];
                    p.groundY[k] = (short) Math.max(p.groundY[k], Math.min(c.g, wtop - 1));
                    p.rock[k] = c.rock;
                    p.rockMix[k] = 0;
                    p.lavaMark[k] |= c.mark;
                    p.overhang[k] = 0;
                    continue;
                }
                if (p.hasWater(k)) {
                    p.waterY[k] = p.poolY[k] = ColumnPatch.NO_WATER;
                    p.flow[k] = 0;
                    p.flags[k] &= (byte) ~(ColumnPatch.RIVER | ColumnPatch.LAKE | ColumnPatch.POND);
                }
                p.groundY[k] = c.g;
                p.lavaY[k] = c.lava;
                p.lavaPoolY[k] = c.pool;
                p.lavaFlow[k] = c.flow;
                // The margin: basalt where there was no rock, cinders or andesite (both mix in gravel, and
                // bamboo grows on gravel: the self-check found it 3 blocks from wide flows).
                // Burnt ground (ROCK_ASH) only where there is no volcanic rock, and the mod lays it only
                // where the surface grew plants (the user, 2026-12-04: "only put the burned terrain
                // where there was actually vegetation, you are placing it on the middle of the volcano").
                if (c.pri == PRI_MARGIN) {
                    int r0 = p.rock[k];
                    if (c.rock == ColumnPatch.ROCK_ASH ? r0 == 0 : (r0 == 0 || r0 == ColumnPatch.ROCK_CINDER || r0 == ColumnPatch.ROCK_ANDESITE)) { p.rock[k] = c.rock; p.rockMix[k] = 0; }
                }
                else { p.rock[k] = c.rock; p.rockMix[k] = 0; }
                p.overhang[k] = 0;
                p.noSnow[k] |= c.warm;
                // (the heat of burnt trees: the hottest flow's)
                int heat = Math.max(ColumnPatch.charHeat(p.lavaMark[k]), ColumnPatch.charHeat(c.mark));
                p.lavaMark[k] = (byte) (((p.lavaMark[k] | c.mark) & ~ColumnPatch.CHAR_HEAT_MASK) | (heat << ColumnPatch.CHAR_HEAT_SHIFT));
                p.capY[k] = (short) Math.min(p.capY[k], c.g - LID_DEPTH);
            }
        }
    }

    // ---- one volcano --------------------------------------------------------

    Lava of(Volcanoes.Volcano v) {
        Lava l = cache.get(v.h);
        if (l != null) return l;
        l = build(v);
        Lava prev = cache.putIfAbsent(v.h, l);
        return prev != null ? prev : l;
    }

    private Lava build(Volcanoes.Volcano v) {
        Lava l = new Lava();
        Map<Long, Cell> cells = l.cells;
        double cx = ox + v.x * cell, cz = oz + v.z * cell, rad = v.radius * cell;
        int bx = (int) Math.floor(cx), bz = (int) Math.floor(cz);

        // 0. Old flows, cooled to basalt ridges (young stratovolcanoes and shields, active or not).
        int old = oldFlows(v);
        OLD_GROUND.set(true);
        try {
        for (int k = 0; k < old; k++) {
            long hk = Hash.of(v.h, 0x4F4C4446L, k);
            double a = 2 * Math.PI * Hash.unit(hk);
            double rr = v.craterShare * 1.2 + 0.08 * Hash.unit(Hash.mix(hk));
            boolean strato = v.kind == Volcanoes.STRATO;
            double end = strato ? 0.45 + 0.45 * Hash.unit(Hash.mix(hk + 1)) : 0.4 + 0.6 * Hash.unit(Hash.mix(hk + 1));
            double r0 = rr * rad;
            int sx = (int) Math.floor(cx + Math.cos(a) * r0), sz = (int) Math.floor(cz + Math.sin(a) * r0);
            if (wet(sx, sz)) continue;
            int len = (int) Math.min(OLD_MAX, Math.max(60, (end - rr) * rad));
            trace(cells, l, hk, sx, sz, cx, cz, Math.cos(a), Math.sin(a), Math.max(0, r0 - 1.5), len, true, strato ? 3 : 6, strato ? 9 : 20, Integer.MAX_VALUE);
        }
        } finally {
            OLD_GROUND.set(false);
        }
        if (!v.active || v.kind == Volcanoes.CALDERA) {
            for (Map.Entry<Long, Cell> e : cells.entrySet()) {
                int x = (int) (e.getKey() >> 32), z = (int) (long) e.getKey();
                l.x0 = Math.min(l.x0, x); l.x1 = Math.max(l.x1, x);
                l.z0 = Math.min(l.z0, z); l.z1 = Math.max(l.z1, z);
            }
            return l;
        }

        // 1. Crater lake, to a level of its own (the user, 2026-12-03: "lava rivers dont
        // form unless the lava inside the active volcano is overflowing (higher than the
        // lowest part of the caldera) / so make it so only 50% overflow, the others are
        // filled with lava to different levels / streams of lava should not appear
        // anywhere else"). The rim's lowest point (spill) sets the brim: OVERFLOW_SHARE
        // of craters are full to it and pour out there; the rest are filled part way,
        // from just over the floor to a block under the brim, and have no stream.
        int[] vent = null, saddle = null;
        int brim = Integer.MIN_VALUE;
        double craterR = v.craterShare * rad;
        int[] pit = craterWater(bx, bz, craterR);
        if (pit == null) pit = descend(bx, bz, bx, bz, craterR * 1.1 + 2);
        List<Long> spillPath = new ArrayList<>();
        int[] sp = spill(pit[0], pit[1], cx, cz, craterR * 1.3 + 3, spillPath);
        boolean overflow = Hash.unit(Hash.of(v.h, 0x4F564552L)) < OVERFLOW_SHARE;
        if (sp != null) {
            int s = sp[0], floorG = g(pit[0], pit[1]);
            ColumnPatch rp = raw(pit[0], pit[1]);
            int pi = ((pit[1] & 15) << 4) | (pit[0] & 15);
            int lv = overflow ? s : Math.min(s - 1, floorG + 1 + (int) ((s - floorG - 1) * (0.1 + 0.8 * Hash.unit(Hash.of(v.h, 0x4C564CL)))));
            if (rp.hasWater(pi)) lv = Math.min(s, Math.max(lv, rp.waterY[pi]));     // a crater lake becomes lava at its level or above
            for (; lv > floorG; lv--) {
                int n = pondAt(cells, pit[0], pit[1], lv, true);
                if (n > 0) { l.craterLake = n; brim = lv; vent = pit; break; }
            }
            if (overflow && brim == s && !wet(sp[1], sp[2])) {
                saddle = new int[] {sp[1], sp[2]};
                // As wide as the rim stream's open lava where it leaves (trace: half - 1.2).
                double wide0 = Math.max(1, Math.min(FLOW_WIDE_MAX, Math.sqrt(Math.max(1, v.height) * rad) / FLOW_SIZE_UNIT));
                outlet(cells, spillPath, brim, Math.max(OUTLET_R, RIM_HALF * wide0 - 1.2));
            }
        }
        if (l.craterLake == 0) {
            // No basin to hold it (a breached or filled crater): a vent pool dug at the summit.
            int[] dug = ventPool(cells, bx, bz, Math.max(2.5, 0.35 * craterR), overflow, Hash.of(v.h, 0x56454E54L));
            if (dug != null) {
                l.craterLake = dug[3]; brim = dug[0]; vent = new int[] {bx, bz};
                saddle = overflow && !wet(dug[1], dug[2]) ? new int[] {dug[1], dug[2]} : null;
            }
        }
        l.overflows = saddle != null;
        if (l.craterLake > 0) {
            l.brim = brim; l.mx = bx; l.mz = bz;
            l.magmaR = 0.8 * craterR * 1.13 + 1;                     // rockAt's magma disc, with the outline's lobes
            l.wallRock = v.kind == Volcanoes.STRATO ? ColumnPatch.ROCK_TUFF : v.kind == Volcanoes.SHIELD ? ColumnPatch.ROCK_BASALT : ColumnPatch.ROCK_CINDER;
        }
        if (DEBUG) System.out.println("crater: pit " + pit[0] + " " + pit[1] + " floor " + g(pit[0], pit[1]) + " spill " + (sp == null ? "none" : sp[0] + " at " + sp[1] + " " + sp[2]) + " overflow " + overflow + " lake " + l.craterLake + " at " + brim);

        // 2. The stream: only from an overflowing crater, out of the rim's lowest point and
        // down the flank. Bigger volcanoes pour wider and longer streams (the half-width
        // grows with size, sqrt of height x radius in blocks, 1 to FLOW_WIDE_MAX times a
        // cinder cone's; a stream runs at least about the volcano's radius).
        if (saddle != null) {
            long hk = Hash.of(v.h, 0x464C4F57L, 7, 0);
            double size = Math.sqrt(Math.max(1, v.height) * rad);
            double wide = Math.max(1, Math.min(FLOW_WIDE_MAX, size / FLOW_SIZE_UNIT));
            double ax = saddle[0] + 0.5 - cx, az = saddle[1] + 0.5 - cz, am = Math.max(1e-6, Math.hypot(ax, az));
            int len = FLOW_MIN + (int) ((FLOW_MAX - FLOW_MIN) * Hash.unit(Hash.mix(hk + 3)));
            len = (int) Math.min(OLD_MAX, Math.max(len, (0.9 + 0.3 * Hash.unit(Hash.mix(hk + 4))) * rad));
            // Open lava at least 3 wide from the rim (the user, 2026-12-04: "lava rivers from
            // the top of the volcano must be bigger than 2 lava wide"): the channel's lava is
            // within half - 1.2 of its line, 0.8 at a half-width of 1.5 (1 or 2 columns);
            // from RIM_HALF it is at least 1.6 (3 columns, more for bigger volcanoes).
            if (trace(cells, l, hk, saddle[0], saddle[1], cx, cz, ax / am, az / am, Math.max(0, am - 1.5), len, false, RIM_HALF * wide, Math.max(4, RIM_HALF + 1.5) * wide, brim)) l.flows++;
        }
        // 2b. Streams from vents on the flank (FLANK_MAX), more the more active
        // the volcano (its age, 0 .. 0.05 for active ones: 0 the most active):
        // 0 or 1 at the least active, up to FLANK_MAX at the most (with the
        // rim's, up to 5 streams: the user, 2026-12-04, "let there be up to 5
        // flows of lava from the volcano (if very active)"). Spread round the
        // volcano; a little narrower than the rim's. Each is fed by a tunnel
        // from the conduit (tunnel, after settle).
        List<int[]> flankVents = new ArrayList<>();
        if (vent != null) {
            double u = Hash.unit(Hash.of(v.h, 0x464C4E4BL));
            double activity = Math.max(0, Math.min(1, 1 - v.age / 0.05));
            int count = Math.min(FLANK_MAX, (int) Math.floor(u * (2 + (FLANK_MAX - 1) * activity)));
            double size = Math.sqrt(Math.max(1, v.height) * rad);
            double wide = Math.max(1, Math.min(FLOW_WIDE_MAX, size / FLOW_SIZE_UNIT));
            double a0 = 2 * Math.PI * Hash.unit(Hash.of(v.h, 0x464C4F57L, 12));
            for (int k = 0; k < count; k++) {
                long hk = Hash.of(v.h, 0x464C4F57L, 11, k);
                double a = a0 + 2 * Math.PI * (k + 0.7 * (Hash.unit(hk) - 0.5)) / count;
                double rr = v.kind == Volcanoes.CONE_FIELD ? FLANK_CONE_RR : FLANK_RR_0 + (FLANK_RR_1 - FLANK_RR_0) * Hash.unit(Hash.mix(hk + 1));
                double r0 = Math.max(rr * rad, craterR * 1.6 + 3);                  // clear of the crater's lake and wall
                // Out along the ray to the first place the vent can be (the user, 2026-12-04:
                // "avoid spawning these lava rivers in places higher than the height level of
                // the volcano top's lava and the lava tunnel must not be placed somewhere it
                // cant get to by following a 45º tunnel from the min y level"): its ground
                // under the crater lake's level, and its tunnel from the conduit at 45 degrees
                // all over minY + 5. None if no such place within FLANK_SEARCH of the radius.
                // Every place along the ray (from clear of the crater, craterR * 1.6 + 3, out
                // to FLANK_SEARCH of the radius) where both hold, and one of them picked by
                // the hash, so the tunnels join the conduit at any height (the user,
                // 2026-12-04: "the lava tunnels dont all need to start from y level 0, they
                // can start from any point in the main shaft"; until then the vent moved in
                // only as far as the limit, so every tunnel reached the bottom).
                double rIn = craterR * 1.6 + 3, rOut = Math.max(rIn, FLANK_SEARCH * rad);
                List<double[]> ok = new ArrayList<>();                              // r, x, z
                for (double r = rIn; r <= rOut; r += 2) {
                    int qx = (int) Math.floor(cx + Math.cos(a) * r), qz = (int) Math.floor(cz + Math.sin(a) * r);
                    if (wet(qx, qz) || cells.containsKey(key(qx, qz))) continue;
                    int gs = g(qx, qz);
                    if (gs + 1 >= brim) continue;                                    // its lava over the crater's
                    List<double[]> tp = tunnelLine(qx, qz, vent[0], vent[1], TUNNEL_REACH_R, hk);
                    double drop = tp.get(tp.size() - 1)[2] * TUNNEL_SLOPE;
                    if (gs - TUNNEL_VENT_DIG - 1 - drop - TUNNEL_R < m.settings.minY + 5) break;   // out of reach, and further out only worse
                    ok.add(new double[] {r, qx, qz});
                }
                if (DEBUG) System.out.println("flank " + k + ": " + ok.size() + " places from " + rIn + " to " + rOut);
                if (ok.isEmpty()) continue;
                double[] pick = ok.get((int) (Hash.unit(Hash.mix(hk + 5)) * ok.size()));
                r0 = pick[0];
                int sx = (int) pick[1], sz = (int) pick[2];
                int len = FLOW_MIN + (int) ((FLOW_MAX - FLOW_MIN) * Hash.unit(Hash.mix(hk + 3)));
                // Open lava 3 wide from the vent (half - 1.2 = 1.4 at the least), for the tunnel's opening.
                if (trace(cells, l, hk, sx, sz, cx, cz, Math.cos(a), Math.sin(a), Math.max(0, r0 - 1.5), len, false, 2.6 * wide, 3.6 * wide, brim - 1)) {
                    l.flows++;
                    flankVents.add(new int[] {sx, sz, k});
                }
            }
        }

        // 3. Safety: no lava near water, every lava block as vanilla would leave it; then the bare margin.
        settle(cells);
        banks(cells);
        if (vent != null) {
            // A wider conduit (the user, 2026-12-04: "make the main shaft larger"; radius 2 / 3 until then).
            conduit(cells, vent[0], vent[1], v.kind == Volcanoes.CONE_FIELD ? 3 : 5);
            chambers(cells, l, v, vent[0], vent[1], brim);
            for (int[] fv : flankVents) tunnel(cells, l, fv[0], fv[1], vent[0], vent[1], Hash.of(v.h, 0x464C4F57L, 11, fv[2]));
        }
        // The bare margin: round lava lakes and ponds MARGIN blocks of basalt; round the
        // streams ASH_R blocks of burnt ground, gravel and coarse dirt (the user, 2026-12-04:
        // "dont put vegetation 5 meters away from lava rivers, that area should have gravel,
        // coarse dirt and vegetation turned to stalks of coal blocks"; the generator's
        // lavaFireBreak burns the trees). The lakes' first, so their rims stay rock.
        List<long[]> lavaCols = new ArrayList<>();
        // Magma crust burns too (the user, 2026-12-04, seed -2930154208071994083 at 3661 108 -158: an
        // unburnt tree two blocks from a crusted pool's magma): crust is lava that hardened on top,
        // a stream's crust stage or a pool crusted over; it takes the streams' burnt margin.
        for (Map.Entry<Long, Cell> e : cells.entrySet()) {
            Cell c = e.getValue();
            boolean lava = c.lava != ColumnPatch.NO_WATER;
            if (lava || c.rock == ColumnPatch.ROCK_MAGMA) lavaCols.add(new long[] {e.getKey(), lava && c.pri == PRI_POND ? 0 : 1, Float.floatToIntBits(1f)});
            // The burnt margin goes on past the crust along the cooled tail, narrowing to 1 block at its end (the user,
            // 2026-12-06: "dont let the gravel/coarse dirt bank stop immediately after the magma section").
            else if (c.ashFade >= 0 && c.warm) lavaCols.add(new long[] {e.getKey(), 2, Float.floatToIntBits(c.ashFade)});
        }
        lavaCols.sort((p, q) -> p[1] != q[1] ? Long.compare(p[1], q[1]) : Long.compare(p[0], q[0]));
        for (long[] kk : lavaCols) {
            int x = (int) (kk[0] >> 32), z = (int) kk[0];
            boolean stream = kk[1] >= 1;
            double fade = Float.intBitsToFloat((int) kk[2]);
            int R = stream ? (int) Math.ceil(1 + (BURN_MAX - 1) * fade) : MARGIN;
            for (int dz = -R; dz <= R; dz++) for (int dx = -R; dx <= R; dx++) {
                int d2 = dx * dx + dz * dz;
                if (d2 > R * R + 1) continue;
                long q = key(x + dx, z + dz);
                if (cells.containsKey(q)) continue;
                if (stream && (d2 > 9 || fade < 1)) { double b = 1 + (burnReach(m.seed, x + dx, z + dz) - 1) * fade; if (d2 > b * b + 0.5) continue; }
                if (wet(x + dx, z + dz)) continue;
                Cell c = new Cell();
                c.g = (short) g(x + dx, z + dz);
                c.rock = stream ? ColumnPatch.ROCK_ASH : ColumnPatch.ROCK_BASALT;
                c.pri = PRI_MARGIN;
                cells.put(q, c);
            }
        }
        for (Map.Entry<Long, Cell> e : cells.entrySet()) {
            int x = (int) (e.getKey() >> 32), z = (int) (long) e.getKey();
            l.x0 = Math.min(l.x0, x); l.x1 = Math.max(l.x1, x);
            l.z0 = Math.min(l.z0, z); l.z1 = Math.max(l.z1, z);
            if (e.getValue().lava != ColumnPatch.NO_WATER) l.lavaColumns++;
        }
        for (long k : l.tunnels.keySet()) {
            int x = (int) (k >> 32), z = (int) k;
            l.x0 = Math.min(l.x0, x); l.x1 = Math.max(l.x1, x);
            l.z0 = Math.min(l.z0, z); l.z1 = Math.max(l.z1, z);
        }
        return l;
    }

    /**
     * The conduit under the crater lake (the user, 2026-12-03: "make the lava
     * from volcanoes go as deep as bedrock"): the lake's columns within r of
     * the vent become PIPE_LAVA (lava from bedrock up), every other column
     * within r + PIPE_WALL_W a PIPE_WALL (solid rock from bedrock to under its
     * ground), so caves and ores never open onto the lava underground.
     */
    private void conduit(Map<Long, Cell> cells, int vx, int vz, int r) {
        int outer = r + PIPE_WALL_W;
        for (int dz = -outer; dz <= outer; dz++) for (int dx = -outer; dx <= outer; dx++) {
            double d2 = dx * dx + dz * dz;
            if (d2 > outer * outer + 1) continue;
            int x = vx + dx, z = vz + dz;
            long q = key(x, z);
            Cell c = cells.get(q);
            if (d2 <= r * r + 1 && c != null && c.lava != ColumnPatch.NO_WATER && c.lava == c.pool && c.pri == PRI_POND) { c.pipe = ColumnPatch.PIPE_LAVA; continue; }
            if (c == null) {
                if (wet(x, z)) continue;               // never next to water (contain keeps lava WATER_CLEAR from it)
                c = new Cell();
                c.g = (short) g(x, z);
                c.rock = ColumnPatch.ROCK_BASALT;
                c.pri = PRI_MARGIN;
                cells.put(q, c);
            }
            c.pipe = ColumnPatch.PIPE_WALL;
        }
    }

    static final int PIPE_WALL_W = 2;

    /**
     * The overflowing lake's way out (the user, 2026-12-04, seed
     * 1570472802633882531 at 15393 172 10778: "the lava river ... doest connect
     * to the lava at the top of the volcano"): the lake fills ground below its
     * level, and the rim between it and its lowest point is ground at that
     * level, so a strip of dry rim (8 blocks there) lay between the lake and
     * the stream leaving the rim point. Along the spill path from the rim point
     * back into the lake, a channel OUTLET_R either side, its bed a block under
     * the level, filled with lava at the level (settle banks it).
     */
    private void outlet(Map<Long, Cell> cells, List<Long> path, int level, double r) {
        HashSet<Long> own = new HashSet<>();                 // the channel's own columns are not the lake
        int ri = (int) Math.ceil(r);
        for (long k : path) {
            Cell on = cells.get(k);
            int x = (int) (k >> 32), z = (int) k;
            // Reached the lake. (Until 2026-12-04 the channel's own first columns counted
            // as the lake, and the opening was the one column at the rim point: "connected
            // to it by a single lava block".)
            if (on != null && on.lava == level && on.pri == PRI_POND && !own.contains(k)) break;
            for (int dz = -ri; dz <= ri; dz++) for (int dx = -ri; dx <= ri; dx++) {
                if (dx * dx + dz * dz > r * r) continue;
                int qx = x + dx, qz = z + dz;
                long q = key(qx, qz);
                int gq = g(qx, qz);
                if (gq > level || wet(qx, qz)) continue;                               // the channel's walls
                Cell c = cells.get(q);
                if (c != null && c.lava == level) continue;
                c = new Cell();
                c.g = (short) Math.min(gq, level - 1);
                c.lava = c.pool = (short) level;
                c.rock = ColumnPatch.ROCK_BASALT;
                c.pri = PRI_POND;
                cells.put(q, c);
                own.add(q);
            }
        }
    }

    /**
     * The tunnel feeding a flank vent at (sx, sz) from the conduit at (px, pz)
     * (the user, 2026-12-04: "lava from vents should be connected through an
     * underground tunnel to the main tunnel"): a round tube TUNNEL_R across along
     * a winding line from the vent to a conduit column (lava from bedrock up),
     * falling TUNNEL_SLOPE blocks per block along it (45 degrees), always
     * TUNNEL_COVER under the ground of each column and its 4 neighbours except
     * where the vent's lava opens into it. The vents are chosen so it stays over
     * minY + 5 all the way. ResonicChunkGenerator.lavaTunnels places it and seals
     * it. None if the vent has no lava or no conduit is reached.
     */
    private void tunnel(Map<Long, Cell> cells, Lava l, int sx, int sz, int px, int pz, long hk) {
        Cell vc = cells.get(key(sx, sz));
        if (vc == null || vc.lava == ColumnPatch.NO_WATER) return;
        int floor = m.settings.minY + 5;                       // over the bedrock (its layer reaches minY + 4)
        // A round tube (the user, 2026-12-04: "the lava tunnel is too straight, not round
        // enough"): balls of TUNNEL_R along the winding line (tunnelLine), its middle falling
        // TUNNEL_SLOPE per block along it from a block under the vent's bed; per column the
        // span of the balls over it.
        List<double[]> line = tunnelLine(sx, sz, px, pz, 0, hk);
        double y0 = vc.g - 1;
        HashMap<Long, double[]> span = new HashMap<>();
        int ri = (int) Math.ceil(TUNNEL_R);
        boolean reached = false;
        for (double[] p : line) {
            Cell on = cells.get(key((int) Math.floor(p[0]), (int) Math.floor(p[1])));
            if (on != null && on.pipe == ColumnPatch.PIPE_LAVA) { reached = true; break; }
            double y = y0 - p[2] * TUNNEL_SLOPE;
            int bx0 = (int) Math.floor(p[0]), bz0 = (int) Math.floor(p[1]);
            for (int dz = -ri; dz <= ri; dz++) for (int dx = -ri; dx <= ri; dx++) {
                int qx = bx0 + dx, qz = bz0 + dz;
                double dh = Math.hypot(qx + 0.5 - p[0], qz + 0.5 - p[1]);
                if (dh > TUNNEL_R) continue;
                double half = Math.sqrt(TUNNEL_R * TUNNEL_R - dh * dh);
                long q = key(qx, qz);
                double[] s = span.get(q);
                if (s == null) span.put(q, new double[] {y - half, y + half});
                else { s[0] = Math.min(s[0], y - half); s[1] = Math.max(s[1], y + half); }
            }
        }
        if (!reached) return;
        List<Long> keys = new ArrayList<>(span.keySet());
        java.util.Collections.sort(keys);
        for (long q : keys) {
            Cell c = cells.get(q);
            if (c != null && c.pipe == ColumnPatch.PIPE_LAVA) continue;
            int qx = (int) (q >> 32), qz = (int) q;
            double[] s = span.get(q);
            int lo = Math.max(floor, (int) Math.ceil(s[0] - 0.5)), hi = (int) Math.floor(s[1] - 0.5);
            if (c != null && c.lava != ColumnPatch.NO_WATER && Math.hypot(qx - sx, qz - sz) <= TUNNEL_R + 1.5) {
                // The opening: the vent's lava columns open straight down into the tube, up to
                // their beds (the user: "only connects to the surface through 1 block").
                hi = c.g;
            } else {
                hi = Math.min(hi, groundAround(cells, qx, qz) - TUNNEL_COVER);
            }
            if (hi < lo) continue;
            addSpan(l, q, lo, hi);
        }
    }

    /** Lava from lo to hi in column q of l's tunnels (a span of its own if apart from the column's other). */
    private static void addSpan(Lava l, long q, int lo, int hi) {
        ColumnPatch.addSpan(l.tunnels.computeIfAbsent(q, kk -> ColumnPatch.noSpans()), lo, hi);
    }

    /**
     * Magma chambers round the conduit (the user, 2026-12-04: "make the main shaft
     * larger with realistic chambers as true volcanoes have"): a wide, flat magma
     * reservoir low down, and for stratovolcanoes and shields a smaller sill higher up
     * the conduit, both bigger the bigger the volcano. Each is a lens with a domed top
     * and a flatter floor and a lobed outline, a little off the conduit's middle but
     * round it, so the conduit runs through it. Kept in the tunnels (one lava span per
     * column) over minY + 5 and TUNNEL_COVER + 2 under the ground round each column;
     * ResonicChunkGenerator.lavaTunnels walls them like the tunnels.
     */
    private void chambers(Map<Long, Cell> cells, Lava l, Volcanoes.Volcano v, int vx, int vz, int brim) {
        int floor = m.settings.minY + 5;
        double size = Math.sqrt(Math.max(1, v.height) * v.radius * cell);
        double s = Math.max(0, Math.min(1, (size - FLOW_SIZE_UNIT) / (2 * FLOW_SIZE_UNIT)));
        boolean field = v.kind == Volcanoes.CONE_FIELD;
        long hk = Hash.of(v.h, 0x43484D42L);
        // The reservoir, its floor 1 to 13 blocks over minY + 5.
        double rh = field ? 6 + 4 * s : 9 + 13 * s, rv = field ? 4 : 5 + 4 * s;
        double yc = floor + 0.7 * rv + 1 + 12 * Hash.unit(Hash.mix(hk + 1));
        chamber(cells, l, vx, vz, rh, rv, yc, hk + 10);
        // The sill: between the reservoir's top + 12 and 25 under the crater lake.
        if (!field) {
            double rh2 = 5 + 6 * s, rv2 = 3 + 2 * s;
            double lo2 = yc + rv + 12 + 0.7 * rv2, hi2 = brim - 25 - rv2;
            if (hi2 >= lo2) chamber(cells, l, vx, vz, rh2, rv2, lo2 + (hi2 - lo2) * Hash.unit(Hash.mix(hk + 2)), hk + 20);
        }
    }

    /** One chamber of chambers: half-width rh, half-height rv (its floor 0.7 of it), middle at height yc. */
    private void chamber(Map<Long, Cell> cells, Lava l, int vx, int vz, double rh, double rv, double yc, long hk) {
        int floor = m.settings.minY + 5;
        double off = 0.3 * rh * Hash.unit(Hash.mix(hk)), oa = 2 * Math.PI * Hash.unit(Hash.mix(hk + 1));
        double mx = vx + 0.5 + Math.cos(oa) * off, mz = vz + 0.5 + Math.sin(oa) * off;
        double p1 = 2 * Math.PI * Hash.unit(Hash.mix(hk + 2)), p2 = 2 * Math.PI * Hash.unit(Hash.mix(hk + 3));
        int R = (int) Math.ceil(rh * 1.35);
        int bx = (int) Math.floor(mx), bz = (int) Math.floor(mz);
        for (int dz = -R; dz <= R; dz++) for (int dx = -R; dx <= R; dx++) {
            int x = bx + dx, z = bz + dz;
            double ddx = x + 0.5 - mx, ddz = z + 0.5 - mz, d = Math.hypot(ddx, ddz), th = Math.atan2(ddz, ddx);
            double edge = rh * (1 + 0.2 * Math.sin(3 * th + p1) + 0.12 * Math.sin(5 * th + p2));
            if (d > edge) continue;
            long q = key(x, z);
            Cell c = cells.get(q);
            if (c != null && c.pipe == ColumnPatch.PIPE_LAVA) continue;
            double half = rv * Math.sqrt(1 - (d / edge) * (d / edge));
            int lo = Math.max(floor, (int) Math.round(yc - 0.7 * half));
            int hi = Math.min((int) Math.round(yc + half), groundAround(cells, x, z) - TUNNEL_COVER - 2);
            if (hi < lo) continue;
            addSpan(l, q, lo, hi);
        }
    }

    /**
     * The tunnel's line from the vent (sx, sz) to the conduit at (px, pz), winding
     * (the user: "too straight"): the straight line pushed aside by two waves, none
     * at either end, up to TUNNEL_WIND x its length (at most TUNNEL_WIND_MAX)
     * either side. Points {x, z, length along it so far}, every quarter block of
     * the straight line, until within stopR of the conduit's middle.
     */
    private static List<double[]> tunnelLine(int sx, int sz, int px, int pz, double stopR, long hk) {
        double ax = sx + 0.5, az = sz + 0.5, bx = px + 0.5, bz = pz + 0.5;
        double d = Math.max(1e-6, Math.hypot(bx - ax, bz - az));
        double ux = (bx - ax) / d, uz = (bz - az) / d;
        double amp = Math.min(TUNNEL_WIND_MAX, TUNNEL_WIND * d);
        double l1 = 30 + 25 * Hash.unit(Hash.mix(hk + 21)), l2 = 12 + 8 * Hash.unit(Hash.mix(hk + 22));
        double f1 = 2 * Math.PI * Hash.unit(Hash.mix(hk + 23)), f2 = 2 * Math.PI * Hash.unit(Hash.mix(hk + 24));
        List<double[]> out = new ArrayList<>();
        double px0 = ax, pz0 = az, s = 0;
        for (double t = 0; t <= d; t += 0.25) {
            double off = amp * Math.sin(Math.PI * t / d) * (0.65 * Math.sin(2 * Math.PI * t / l1 + f1) + 0.35 * Math.sin(2 * Math.PI * t / l2 + f2));
            double x = ax + ux * t - uz * off, z = az + uz * t + ux * off;
            s += Math.hypot(x - px0, z - pz0);
            px0 = x; pz0 = z;
            out.add(new double[] {x, z, s});
            if (Math.hypot(bx - x, bz - z) <= stopR) break;
        }
        return out;
    }

    /**
     * Banks that slope into the land (the user, 2026-12-04: "the basalt/blackstone
     * lava river bank is too small and doesnt adjust to terrain, lava is heavy so
     * it shoudln't be held back by a single layer of b/b. so adjust it to terrain
     * over a few blocks"): where lava stands over the ground beside it, held by a
     * bank one column wide (the stream's own, or settle's), the ground round it
     * rises to the lava's level at a column's distance and falls BANK_SLOPE per
     * block from there, out to BANK_R blocks, as volcanic rock. Only ever raised;
     * lava level with the land (or below it) changes nothing.
     */
    private void banks(Map<Long, Cell> cells) {
        List<long[]> lava = new ArrayList<>();                    // key, level
        for (Map.Entry<Long, Cell> e : cells.entrySet()) {
            Cell c = e.getValue();
            if (c.lava != ColumnPatch.NO_WATER) lava.add(new long[] {e.getKey(), c.pool});
        }
        java.util.Collections.sort(lava, (p, q) -> Long.compare(p[0], q[0]));
        HashMap<Long, Integer> want = new HashMap<>();
        for (long[] lc : lava) {
            int x = (int) (lc[0] >> 32), z = (int) lc[0], level = (int) lc[1];
            for (int dz = -BANK_R; dz <= BANK_R; dz++) for (int dx = -BANK_R; dx <= BANK_R; dx++) {
                double d = Math.hypot(dx, dz);
                if (d < 1 || d > BANK_R) continue;
                int h = level - (int) Math.ceil((d - 1) * BANK_SLOPE);
                long q = key(x + dx, z + dz);
                Integer w = want.get(q);
                if (w == null || h > w) want.put(q, h);
            }
        }
        List<Long> keys = new ArrayList<>(want.keySet());
        java.util.Collections.sort(keys);
        for (long q : keys) {
            Cell c = cells.get(q);
            if (c != null && c.lava != ColumnPatch.NO_WATER) continue;
            int qx = (int) (q >> 32), qz = (int) q;
            int h = want.get(q), gq = c != null ? c.g : g(qx, qz);
            if (h <= gq || wet(qx, qz)) continue;
            if (c == null) { c = new Cell(); c.pri = PRI_MID; cells.put(q, c); }
            c.g = (short) h;
            c.rock = ColumnPatch.ROCK_BASALT;
        }
    }

    /** Banks: rising to the lava's level beside it, falling this many blocks per block, out to BANK_R blocks. */
    static final double BANK_SLOPE = 1.0;
    static final int BANK_R = 6;

    /** The lowest final ground of column (x, z) and its 4 neighbours (the cells' where painted). */
    private int groundAround(Map<Long, Cell> cells, int x, int z) {
        int low = Integer.MAX_VALUE;
        for (int d = -1; d < 4; d++) {
            int nx = d < 0 ? x : x + DX[d], nz = d < 0 ? z : z + DZ[d];
            Cell c = cells.get(key(nx, nz));
            low = Math.min(low, c != null ? c.g : g(nx, nz));
        }
        return low;
    }

    /** Tunnels: this far under the ground round them. */
    static final int TUNNEL_COVER = 3;
    /** Tunnels: blocks down per block along them towards the conduit (1: 45 degrees), and their radius (round, about 5 across; 3 x 4 blocks, square, until 2026-12-04). */
    static final double TUNNEL_SLOPE = 1.0, TUNNEL_R = 2.3;
    /** Tunnels wind up to this share of their length either side of the straight line, at most TUNNEL_WIND_MAX blocks. */
    static final double TUNNEL_WIND = 0.12, TUNNEL_WIND_MAX = 10;
    /** A flank vent's check: its tunnel ends this near the conduit's middle (the narrowest conduit's), and its bed may be dug this much under its ground. */
    static final double TUNNEL_REACH_R = 2;
    static final int TUNNEL_VENT_DIG = 2;
    /** Flank vents are looked for out to this share of the volcano's radius. */
    static final double FLANK_SEARCH = 0.6;

    /** The outlet channel is at least this many blocks either side of its line (else as wide as the stream's open lava). */
    static final double OUTLET_R = 2;

    /** The lake water column (not a river's or the sea's) nearest (cx, cz) within r blocks, or null. */
    private int[] craterWater(int cx, int cz, double r) {
        int[] best = null;
        double bd = Double.MAX_VALUE;
        int ri = (int) Math.ceil(r);
        for (int dz = -ri; dz <= ri; dz++) for (int dx = -ri; dx <= ri; dx++) {
            double d = Math.hypot(dx, dz);
            if (d > r || d >= bd) continue;
            int x = cx + dx, z = cz + dz;
            ColumnPatch rp = raw(x, z);
            int i = ((z & 15) << 4) | (x & 15);
            if (!rp.hasWater(i) || (rp.flags[i] & (ColumnPatch.RIVER | ColumnPatch.OCEAN)) != 0) continue;
            bd = d;
            best = new int[] {x, z};
        }
        return best;
    }

    /** Follows the ground strictly down from (x, z) to a low column within maxR blocks of (cx, cz); stops at water. */
    private int[] descend(int x, int z, int cx, int cz, double maxR) {
        for (int step = 0; step < 600; step++) {
            if (wet(x, z)) break;
            int gc = g(x, z), bx = x, bz = z, best = gc;
            for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                int nx = x + dx, nz = z + dz;
                if (Math.hypot(nx - cx, nz - cz) > maxR) continue;
                int gn = g(nx, nz);
                if (wet(nx, nz)) gn = Math.min(gn, best - 1) ;           // water is the bottom
                if (gn < best) { best = gn; bx = nx; bz = nz; }
            }
            if (bx == x && bz == z) break;
            x = bx; z = bz;
        }
        return new int[] {x, z};
    }

    /**
     * Fills the hollow at (x, z) with lava to the highest level that stays
     * inside: crater (up to 3 blocks, or a lake's own level, CRATER_MAX
     * columns) or a flow's end (up to 2, POND_MAX columns, no water near).
     * Returns the number of columns filled (0: none would hold).
     */
    private int pond(Map<Long, Cell> cells, int x, int z, boolean crater) {
        if (wet(x, z)) return 0;
        int g0 = g(x, z);
        for (int lv = g0 + 2; lv > g0; lv--) {
            int n = pondAt(cells, x, z, lv, crater);
            if (n > 0) return n;
        }
        return 0;
    }

    /** Fills the hollow at (x, z) with lava to level lv if it holds there; the number of columns (0: it would not). */
    private int pondAt(Map<Long, Cell> cells, int x, int z, int lv, boolean crater) {
        List<Long> set = fill(x, z, lv, crater ? CRATER_MAX : POND_MAX, crater);
        if (DEBUG) System.out.println("pond at " + x + " " + z + " g0 " + g(x, z) + " level " + lv + " crater " + crater + ": " + (set == null ? why : set.size()));
        if (set == null) return 0;
        for (long q : set) {
            int qx = (int) (q >> 32), qz = (int) q;
            Cell c = new Cell();
            c.g = (short) g(qx, qz);
            c.lava = c.pool = (short) lv;
            c.rock = ColumnPatch.ROCK_BASALT;
            c.pri = PRI_POND;
            c.convert = wet(qx, qz);
            put(cells, q, c);
        }
        return set.size();
    }

    /**
     * A lava pool dug into the summit at (x, z), radius r: its rim is the ring
     * just outside, the brim the lowest column of that ring. Full to the brim
     * if overflow (the stream leaves over that column), else 1 or 2 under it.
     * The bed is carved 1 to 2 blocks under the level. Returns {level, brim
     * column x, z, columns}, or null (water there, or nothing to dig).
     */
    private int[] ventPool(Map<Long, Cell> cells, int x, int z, double r, boolean overflow, long h) {
        int ri = (int) Math.ceil(r + 1.5), low = Integer.MAX_VALUE, lx = 0, lz = 0;
        for (int dz = -ri; dz <= ri; dz++) for (int dx = -ri; dx <= ri; dx++) {
            double d = Math.hypot(dx, dz);
            if (d <= r - 0.5) { if (wet(x + dx, z + dz)) return null; continue; }
            if (d > r + 1.5) continue;
            int gg = g(x + dx, z + dz);
            if (gg < low) { low = gg; lx = x + dx; lz = z + dz; }
        }
        int level = overflow ? low : low - 1 - (int) (2 * Hash.unit(h));
        List<long[]> set = new ArrayList<>();
        for (int dz = -ri; dz <= ri; dz++) for (int dx = -ri; dx <= ri; dx++) {
            double d = Math.hypot(dx, dz);
            if (d > r - 0.5) continue;
            set.add(new long[] {key(x + dx, z + dz), d < 0.6 * r ? 2 : 1});
        }
        if (set.isEmpty()) return null;
        for (long[] e : set) {
            int qx = (int) (e[0] >> 32), qz = (int) e[0];
            Cell c = new Cell();
            c.g = (short) Math.min(g(qx, qz), level - (int) e[1]);
            c.lava = c.pool = (short) level;
            c.rock = ColumnPatch.ROCK_BASALT;
            c.pri = PRI_POND;
            put(cells, e[0], c);
        }
        return new int[] {level, lx, lz, set.size()};
    }

    /**
     * The level at which the crater round (px, pz) spills over its rim, and
     * the rim's lowest point there: {level, x, z}, or null. A priority flood
     * from the pit, lowest column first, until it gets more than outR from
     * the centre; the spill level is the highest ground it had to cross, and
     * the rim point the last column at that height on its way out.
     */
    private int[] spill(int px, int pz, double cx, double cz, double outR, List<Long> path) {
        java.util.PriorityQueue<long[]> q = new java.util.PriorityQueue<>((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        HashMap<Long, Long> from = new HashMap<>();
        long k0 = key(px, pz);
        from.put(k0, k0);
        q.add(new long[] {g(px, pz), k0});
        int level = Integer.MIN_VALUE;
        for (int pops = 0; !q.isEmpty() && pops < SPILL_MAX; pops++) {
            long[] e = q.poll();
            long k = e[1];
            int x = (int) (k >> 32), z = (int) k;
            level = Math.max(level, (int) e[0]);
            if (Math.hypot(x + 0.5 - cx, z + 0.5 - cz) > outR) {
                long s = k;
                for (int guard = 0; guard < SPILL_MAX && s != k0 && g((int) (s >> 32), (int) s) < level; guard++) s = from.get(s);
                // The way back from the rim point to the pit (4-connected, no column over level).
                if (path != null) for (long t = s, guard = 0; guard < SPILL_MAX; guard++) { path.add(t); if (t == k0) break; t = from.get(t); }
                return new int[] {level, (int) (s >> 32), (int) s};
            }
            for (int d = 0; d < 4; d++) {
                int nx = x + DX[d], nz = z + DZ[d];
                long nk = key(nx, nz);
                if (from.containsKey(nk)) continue;
                from.put(nk, k);
                q.add(new long[] {g(nx, nz), nk});
            }
        }
        return null;
    }

    /** The columns joined to (x, z) whose ground is below level, or null if more than max, or water that cannot become lava. */
    private List<Long> fill(int x, int z, int level, int max, boolean crater) {
        List<Long> out = new ArrayList<>();
        HashSet<Long> seen = new HashSet<>();
        ArrayDeque<int[]> q = new ArrayDeque<>();
        q.add(new int[] {x, z});
        seen.add(key(x, z));
        while (!q.isEmpty()) {
            int[] c = q.poll();
            int cxx = c[0], czz = c[1];
            ColumnPatch rp = raw(cxx, czz);
            int i = ((czz & 15) << 4) | (cxx & 15);
            if (rp.hasWater(i)) {
                if (!crater) { why = "water"; return null; }
                if ((rp.flags[i] & (ColumnPatch.RIVER | ColumnPatch.OCEAN)) != 0) { why = "river/sea at " + cxx + " " + czz; return null; }  // an outlet or the sea: it would not hold
                if (Math.max(rp.waterY[i], rp.poolY[i]) > level) { why = "higher water " + rp.waterY[i]; return null; }
            } else if (!crater) {
                for (int dz = -WATER_CLEAR; dz <= WATER_CLEAR; dz++) for (int dx = -WATER_CLEAR; dx <= WATER_CLEAR; dx++)
                    if (wet(cxx + dx, czz + dz)) return null;
            }
            out.add(key(cxx, czz));
            if (out.size() > max) { why = "too big"; return null; }
            for (int d = 0; d < 4; d++) {
                int nx = cxx + DX[d], nz = czz + DZ[d];
                long k = key(nx, nz);
                if (seen.contains(k)) continue;
                if (g(nx, nz) >= level) continue;                         // the rim
                seen.add(k);
                q.add(new int[] {nx, nz});
            }
        }
        return out;
    }

    static boolean DEBUG = false;
    private String why = "";

    private static final int[] DX = {1, -1, 0, 0}, DZ = {0, 0, 1, -1};

    /** One flow from (x, z): traces it and paints it into cells. False if it went nowhere. */
    private boolean trace(Map<Long, Cell> cells, Lava l, long hk, int x, int z, double cx, double cz,
                          double mx, double mz, double minR, int len, boolean cooled, double hLo, double hHi, int startLevel) {
        List<int[]> path = new ArrayList<>();          // x, z, ground
        List<Double> along = new ArrayList<>();
        HashSet<Long> visited = new HashSet<>();
        double s = 0;
        int flat = 0, low = g(x, z);
        int end = 0;                                   // 0 length, 1 water, 2 hollow
        int wx = 0, wz = 0;                            // the water column it reached (end 1)
        path.add(new int[] {x, z, g(x, z)});
        along.add(0.0);
        visited.add(key(x, z));
        while (s < len) {
            int gc = g(x, z);
            double bestScore = Double.NEGATIVE_INFINITY;
            int bx = 0, bz = 0, bdx = 0, bdz = 0;
            boolean toWater = false;
            for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                int nx = x + dx, nz = z + dz;
                if (visited.contains(key(nx, nz))) continue;
                if (Math.hypot(nx + 0.5 - cx, nz + 0.5 - cz) < minR) continue;   // never back towards the summit
                int gn = g(nx, nz);
                boolean w = wet(nx, nz);
                // Only down, but out of a dip up to CLIMB over the lowest ground so far (the lava
                // fills it and spills on, as water does; old flows filled small dips too).
                if (gn > (cooled ? gc + 2 : Math.min(gc + CLIMB, low + CLIMB)) && !w) continue;
                double step = (dx != 0 && dz != 0) ? Math.sqrt(2) : 1;
                double score = (gc - gn) / step
                    + 0.6 * (Hash.unit(Hash.of(hk, nx, nz)) - 0.5)
                    + 0.5 * (dx * mx + dz * mz) / step;
                if (score > bestScore) { bestScore = score; bx = nx; bz = nz; bdx = dx; bdz = dz; toWater = w; }
            }
            if (bestScore == Double.NEGATIVE_INFINITY) { end = 2; break; }
            if (toWater) { end = 1; wx = bx; wz = bz; break; }
            int gn = g(bx, bz);
            flat = gn >= Math.min(gc, low) ? flat + 1 : 0;
            low = Math.min(low, gn);
            if (flat > MAX_FLAT) break;                // spread out on a plain
            double step = (bdx != 0 && bdz != 0) ? Math.sqrt(2) : 1;
            s += step;
            double nm = Math.hypot(bdx, bdz);
            mx = 0.7 * mx + 0.3 * bdx / nm;
            mz = 0.7 * mz + 0.3 * bdz / nm;
            double mm = Math.hypot(mx, mz);
            if (mm > 0) { mx /= mm; mz /= mm; }
            x = bx; z = bz;
            path.add(new int[] {x, z, gn});
            along.add(s);
            visited.add(key(x, z));
        }
        if (DEBUG) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < path.size(); i += 8) sb.append(path.get(i)[2]).append(i + 8 < path.size() ? " " : "");
            System.out.println("flow from " + path.get(0)[0] + " " + path.get(0)[1] + ": " + path.size() + " steps, " + (int) s + " of " + len + " blocks, end " + end + ", flat " + flat + ", ground " + sb);
        }
        if (path.size() < 4) return false;
        double total = Math.max(s, 1);
        double scale = Math.max(total, len * 0.5);     // a short flow (into water or a hollow) cools less far
        // The lava surface along the path: the ground's, never rising (the user, 2026-12-03:
        // "rivers of lava should flow down in a slope like water does, not through
        // unconnected steps"; until then the open channel was flat terraces, each held by
        // a dam of crust). Each column takes the surface of its nearest path point, carved
        // (or filled) to a bed a block under it; settle() then gives every step down the
        // flowing or falling lava vanilla would pour over it, as a river's steps are.
        // A dip fills to the lowest ground still ahead of it (the next barrier), so it
        // becomes a pool the stream spills out of.
        int n = path.size();
        int[] surf = new int[n], ahead = new int[n];
        int open = 0;
        while (open < n && along.get(open) / scale < OPEN) open++;
        for (int i = n - 1, m = Integer.MIN_VALUE; i >= 0; i--) { if (i < open) m = Math.max(m, path.get(i)[2]); ahead[i] = i < open ? m : path.get(i)[2]; }
        int lvl = startLevel;
        for (int i = 0; i < n; i++) { lvl = Math.min(lvl, ahead[i]); surf[i] = lvl; }
        HashMap<Long, double[]> nearest = new HashMap<>();      // column -> {distance, path index}
        for (int i = 0; i < n; i++) {
            int[] pt = path.get(i);
            double half = hLo + (hHi - hLo) * Math.min(1, along.get(i) / len);
            double out = cooled ? half : Math.max(0.8, half - 1.2) + BANK_MAX;   // the widest bank (bank())
            int rCol = (int) Math.ceil(out);
            for (int dz = -rCol; dz <= rCol; dz++) for (int dx = -rCol; dx <= rCol; dx++) {
                double d = Math.hypot(dx, dz);
                if (d > out) continue;
                long k = key(pt[0] + dx, pt[1] + dz);
                double[] o = nearest.get(k);
                if (o == null || d < o[0]) nearest.put(k, new double[] {d, i});
            }
        }
        List<Long> order = new ArrayList<>(nearest.keySet());
        java.util.Collections.sort(order);
        for (long k : order) {
            double[] o = nearest.get(k);
            int i = (int) o[1];
            double d = o[0];
            int qx = (int) (k >> 32), qz = (int) k;
            if (wet(qx, qz)) continue;
            // Each column's stage from its distance along the stream give or take COOL_BLEND / 2,
            // so lava, magma crust and basalt mix over about COOL_BLEND blocks where one turns
            // into the next (the user, 2026-12-04: "make the transition from lava river to
            // magma river to basalt not be immediate, let it occur over 5 blocks or so").
            double jit = (Hash.unit(Hash.mix(k * 0x9E3779B97F4A7C15L + hk)) - 0.5) * COOL_BLEND;
            double f = (along.get(i) + jit) / scale;
            double half = hLo + (hHi - hLo) * Math.min(1, along.get(i) / len);
            double core = Math.max(0.8, half - 1.2);
            // The bank round the lava or magma: 1 to 3 blocks of basalt by the open lava, 1 to 2 by
            // the crust, varying along and across the stream (until 2026-12-05 always about one;
            // the user: "the border of lava rivers is always 1 block wide, u can let it be up to 3
            // wide at places (the magma part of them can have borders 1-2 wide)").
            double bank = cooled ? half - core : bank(qx, qz, f);
            if (d > core + bank) continue;
            boolean outer = !cooled && d > half;            // past the old one-block bank: rock on the ground, not raised
            int gq = g(qx, qz);
            Cell c = new Cell();
            if (cooled) {
                // An old flow: a low basalt ridge, a block over the ground along its middle.
                c.g = (short) (gq + (d <= core ? 1 : 0)); c.rock = ColumnPatch.ROCK_BASALT; c.pri = PRI_LOW; c.warm = false;
            } else if (f < OPEN) {
                int p = surf[i];
                if (d <= core && gq <= p + 2) {
                    // Bed: carved to a block under the surface, a dip's own floor down to POOL_DEEP under it.
                    c.g = (short) (gq >= p ? p - 1 : Math.max(gq, p - POOL_DEEP)); c.lava = c.pool = (short) p; c.rock = ColumnPatch.ROCK_BASALT; c.pri = PRI_LAVA;
                } else if (outer) {
                    c.g = (short) gq; c.rock = ColumnPatch.ROCK_BASALT; c.pri = PRI_LOW;                  // the wider bank: basalt on the ground
                } else {
                    c.g = (short) Math.max(gq, p); c.rock = ColumnPatch.ROCK_BASALT; c.pri = PRI_MID;     // the bank, solid to the lava's level
                }
            } else if (f < CRUST) {
                if (d <= core) { c.g = (short) (gq + 1); c.rock = ColumnPatch.ROCK_MAGMA; c.pri = PRI_MID; }
                else { c.g = (short) (gq + (outer ? 0 : 1)); c.rock = ColumnPatch.ROCK_BASALT; c.pri = PRI_LOW; }
            } else if (d > half) {
                continue;                                    // cooled to basalt: the bank as it was
            } else {
                c.g = (short) (gq + (d <= core ? 2 : 1)); c.rock = ColumnPatch.ROCK_BASALT; c.pri = PRI_LOW;
                // The trees it burned still stand in it, as coal (the mod's charredTrees), shorter
                // where they burned hotter or longer: near where the stream's crust ends and along
                // its middle (the user, 2026-12-05: "make the coal trees closer to the lava section
                // or middle of the basalt section shorter").
                double fEnd = total / scale;
                double ta = Math.max(0, Math.min(1, (f - CRUST) / Math.max(1e-6, fEnd - CRUST)));
                double nearLava = 1 - ta * ta * (3 - 2 * ta);
                // Either is enough on its own (the user: the ones near the centre did not look shorter): the middle third of the width counts as fully hot.
                double dm = Math.max(0, Math.min(1, (d / Math.max(0.5, half) - 0.33) / 0.67));
                double nearMiddle = 1 - dm * dm * (3 - 2 * dm);
                int heat = (int) Math.round(7 * Math.max(0, Math.min(1, 1 - (1 - nearLava) * (1 - nearMiddle))));
                c.mark = (byte) (ColumnPatch.CHAR_TREES | (heat << ColumnPatch.CHAR_HEAT_SHIFT));
                c.ashFade = (float) (1 - ta);
            }
            put(cells, k, c);
        }
        int[] last = path.get(path.size() - 1);
        // Lava that had cooled (an old flow, or a stream's crust or basalt) when it reached
        // water runs on into it a little (the user, 2026-12-05: "when lava rivers (at any
        // stage but active) reach a body of water, dont immediately stop them, let them
        // spread around a bit in it"); open lava there quenches to obsidian, as before.
        boolean openFront = !cooled && total / scale < OPEN;
        if (end == 1 && !openFront) intoWater(cells, hk, wx, wz, mx, mz, hHi, cooled);
        if (cooled) return true;
        if (end == 1 && openFront) {
            // The front reached water: it quenched to obsidian.
            for (int i = Math.max(0, path.size() - 3); i < path.size(); i++) {
                int[] pt = path.get(i);
                Cell c = new Cell();
                c.g = (short) pt[2]; c.rock = ColumnPatch.ROCK_OBSIDIAN; c.pri = PRI_OBSIDIAN;
                put(cells, key(pt[0], pt[1]), c);
            }
        } else if (end == 2 && along.get(path.size() - 1) / scale < CRUST) {
            if (pond(cells, last[0], last[1], false) > 0) l.ponds++;
        }
        return true;
    }

    /**
     * A flow that reached water cooled (intoWater): it spreads on into the water as a
     * fan of rock on the bed, out to about WATER_SPREAD_MIN .. WATER_SPREAD_MAX blocks
     * past the shore plus its half width (half), ahead of it (mx, mz) and to the sides,
     * a ragged lobe. Its top is a block under the water's surface where it comes in
     * and falls SPREAD_DROP blocks to the fan's edge; the bed is only raised, and
     * water stays over all of it (LavaFlows.apply: ColumnPatch.LAVA_BED).
     */
    private void intoWater(Map<Long, Cell> cells, long hk, int sx, int sz, double mx, double mz, double half, boolean cooled) {
        if (!wet(sx, sz)) return;
        double reach = WATER_SPREAD_MIN + (WATER_SPREAD_MAX - WATER_SPREAD_MIN) * Hash.unit(Hash.mix(hk + 21)) + 0.5 * half;
        java.util.ArrayDeque<int[]> queue = new java.util.ArrayDeque<>();
        HashSet<Long> seen = new HashSet<>();
        queue.add(new int[] {sx, sz});
        seen.add(key(sx, sz));
        int n = 0;
        while (!queue.isEmpty() && n < WATER_SPREAD_COLUMNS) {
            int[] q = queue.poll();
            int x = q[0], z = q[1];
            double dx = x - sx, dz = z - sz;
            double ahead = dx * mx + dz * mz, side = Math.abs(dx * mz - dz * mx);
            double lobe = 1 + 0.35 * core.util.Noise.fbm(hk ^ 0x5350524CL, x / 7.0, z / 7.0, 2);
            double e = Math.hypot(Math.max(0, ahead) / reach, side / (0.7 * reach)) + Math.max(0, -ahead) / 3.0;
            if (e > lobe) continue;
            ColumnPatch rp = raw(x, z);
            int i = ((z & 15) << 4) | (x & 15);
            int top = (rp.poolY[i] != ColumnPatch.NO_WATER ? Math.min(rp.waterY[i], rp.poolY[i]) : rp.waterY[i]) - 1;
            int gq = rp.groundY[i];
            long k = key(x, z);
            if (!cells.containsKey(k)) {
                Cell c = new Cell();
                c.g = (short) Math.max(gq, top - (int) Math.floor(SPREAD_DROP * e / lobe));
                c.rock = ColumnPatch.ROCK_BASALT; c.pri = PRI_LOW; c.warm = !cooled; c.mark = ColumnPatch.LAVA_BED;
                cells.put(k, c);
                n++;
            }
            for (int d = 0; d < 4; d++) {
                int nx = x + DX[d], nz = z + DZ[d];
                if (seen.add(key(nx, nz)) && wet(nx, nz)) queue.add(new int[] {nx, nz});
            }
        }
    }

    /** intoWater: how far a flow runs on into water (blocks, plus half its width), how far its top falls to the fan's edge, most columns. */
    static final int WATER_SPREAD_MIN = 8, WATER_SPREAD_MAX = 20, SPREAD_DROP = 4, WATER_SPREAD_COLUMNS = 2500;

    /**
     * How many old basalt flows volcano v has (as Volcano.rockAt drew them
     * before they were traced): young stratovolcanoes 2-6, shields up to 12,
     * fewer the older.
     */
    static int oldFlows(Volcanoes.Volcano v) {
        double u = Hash.unit(Hash.mix(v.h + 20));
        if (v.kind == Volcanoes.STRATO) return v.age < 0.35 ? 2 + (int) (4 * (1 - v.age / 0.35) * u) : 0;
        if (v.kind == Volcanoes.SHIELD) return (int) ((4 + 8 * u) * Math.max(0, 1 - v.age / 0.6));
        return 0;
    }

    /** Keeps the cell of higher priority; of equal ones, the higher ground. */
    private static void put(Map<Long, Cell> cells, long k, Cell c) {
        Cell o = cells.get(k);
        if (o == null || c.pri > o.pri || (c.pri == o.pri && c.lava == ColumnPatch.NO_WATER && o.lava == ColumnPatch.NO_WATER && c.g > o.g)
            || (c.pri == o.pri && c.lava != ColumnPatch.NO_WATER && o.lava != ColumnPatch.NO_WATER && c.lava > o.lava)) cells.put(k, c);
    }

    /**
     * Makes every lava block one vanilla leaves as it is (no fluid ticks are
     * scheduled, but a block update must change nothing either), as river
     * water's steps are. Lava within WATER_CLEAR of water that is not part of
     * a crater lake first turns to crust. Then, until nothing changes:
     *   1. a column's sources stand at least a block deep (a flowing block on
     *      bare rock would spread sideways);
     *   2. beside every source block there is rock or lava at its height:
     *      a lower lava column gets lava up to it (falling lava, a flowing
     *      top), a dry column is raised to it (a bank), water crusts it;
     *   3. a flowing top has a source or falling lava beside it at its height
     *      (so its level is 2), else it is lowered to where one is;
     *   4. no flowing or falling block over falling lava has 3 sources beside
     *      it (vanilla would spread it sideways too): the sources under it
     *      rise to there.
     * Each rule only raises lava to a source beside it, or lowers it where
     * none is, so this ends; after SETTLE_PASSES whatever still breaks a rule
     * turns to crust.
     */
    private void settle(Map<Long, Cell> cells) {
        clearWater(cells);
        for (int pass = 0; pass < SETTLE_PASSES + 64; pass++) {
            boolean last = pass >= SETTLE_PASSES, changed = false;
            List<Long> keys = new ArrayList<>(cells.keySet());
            java.util.Collections.sort(keys);
            for (long k : keys) {
                Cell c = cells.get(k);
                if (c.lava == ColumnPatch.NO_WATER) continue;
                int x = (int) (k >> 32), z = (int) k;
                if (c.pool <= c.g || c.lava < c.pool) { crust(c); changed = true; continue; }
                boolean bad = false;
                for (int d = 0; d < 4 && !bad; d++) {
                    int nx = x + DX[d], nz = z + DZ[d];
                    long nk = key(nx, nz);
                    Cell nc = cells.get(nk);
                    int ng = nc != null ? nc.g : g(nx, nz);
                    boolean water = wet(nx, nz) && (nc == null || !nc.convert);
                    int reach = nc != null && nc.lava != ColumnPatch.NO_WATER ? Math.max(ng, nc.lava) : ng;
                    if (water && c.pool > ng) bad = true;
                    else if (reach < c.pool) {
                        if (last) bad = true;
                        else if (nc != null && nc.lava != ColumnPatch.NO_WATER) { nc.lava = c.pool; changed = true; }
                        else {
                            if (nc == null) { nc = new Cell(); nc.rock = ColumnPatch.ROCK_BASALT; nc.pri = PRI_MID; cells.put(nk, nc); }
                            nc.g = c.pool; changed = true;
                        }
                    }
                }
                if (bad) { crust(c); changed = true; continue; }
                if (c.lava > c.pool) {
                    // 3. a source or falling lava beside the flowing top
                    int top = c.lava;
                    while (top > c.pool && !feeds(cells, x, z, top)) top--;
                    if (top != c.lava) { c.lava = (short) top; changed = true; }
                    // 4. over falling lava, no 3 sources beside
                    for (int y = c.lava; y > c.pool + 1; y--) {
                        if (sourcesBeside(cells, x, z, y) < 3) continue;
                        if (last) { crust(c); }
                        else c.pool = (short) y;
                        changed = true;
                        break;
                    }
                }
            }
            if (!changed) break;
        }
        for (Cell c : cells.values()) c.flow = (byte) (c.lava != ColumnPatch.NO_WATER && c.lava > c.pool ? 2 : 0);
    }

    static final int SETTLE_PASSES = 200;

    /** Lava state at height y of column (x, z): 0 none, 1 source, 2 falling, 3 flowing top. */
    private int lavaAt(Map<Long, Cell> cells, int x, int z, int y) {
        Cell c = cells.get(key(x, z));
        if (c == null || c.lava == ColumnPatch.NO_WATER || y <= c.g || y > c.lava) return 0;
        if (y <= c.pool) return 1;
        return y < c.lava ? 2 : 3;
    }

    /** True if a neighbour of (x, z) has a source or falling lava at height y. */
    private boolean feeds(Map<Long, Cell> cells, int x, int z, int y) {
        for (int d = 0; d < 4; d++) {
            int s = lavaAt(cells, x + DX[d], z + DZ[d], y);
            if (s == 1 || s == 2) return true;
        }
        return false;
    }

    private int sourcesBeside(Map<Long, Cell> cells, int x, int z, int y) {
        int n = 0;
        for (int d = 0; d < 4; d++) if (lavaAt(cells, x + DX[d], z + DZ[d], y) == 1) n++;
        return n;
    }

    /** Lava within WATER_CLEAR of water that is not a crater lake turning to lava becomes crust. */
    private void clearWater(Map<Long, Cell> cells) {
        for (Map.Entry<Long, Cell> e : cells.entrySet()) {
            Cell c = e.getValue();
            if (c.lava == ColumnPatch.NO_WATER || c.convert) continue;
            int x = (int) (e.getKey() >> 32), z = (int) (long) e.getKey();
            boolean near = false;
            for (int dz = -WATER_CLEAR; dz <= WATER_CLEAR && !near; dz++) for (int dx = -WATER_CLEAR; dx <= WATER_CLEAR; dx++) {
                if (!wet(x + dx, z + dz)) continue;
                Cell w = cells.get(key(x + dx, z + dz));
                if (w != null && w.convert) continue;
                near = true;
                break;
            }
            if (near) crust(c);
        }
    }

    private static void crust(Cell c) {
        c.g = (short) Math.max(c.g, c.lava);
        c.lava = c.pool = ColumnPatch.NO_WATER;
        c.flow = 0;
        c.rock = ColumnPatch.ROCK_MAGMA;
    }
}
