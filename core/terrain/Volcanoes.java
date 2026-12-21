package core.terrain;

import static core.util.Noise.smoothstep;

import core.rivers.ColumnPatch;
import core.util.Hash;
import core.util.Noise;
import java.util.ArrayList;
import java.util.List;

/**
 * Volcanoes of a plate world (TECTONICS-PLAN.md step 4): where they stand,
 * what kind and size they are, and the ground they add. A pure function of the
 * seed and GLOBAL node coordinates (node units, 16 blocks at xz scale 1), so
 * every region sees the same volcanoes.
 *
 * WHERE. One candidate per CELL x CELL nodes, kept with a chance that comes
 * from the plates at that point (Plates.Sample, Boundaries):
 *   arcs: on the overriding plate above an ocean going under, on the range's
 *       crest (the Andes, the Cascades, Japan), by far the most;
 *   rifts: along diverging boundaries on land (East Africa);
 *   hotspots: sparse plumes anywhere on land, a cluster each (Yellowstone);
 *   collisions: fields and calderas in belts where continents meet (Anatolia);
 *   a thin background of scattered volcanic fields.
 * Each cell tries TRIES spots and keeps the likeliest. Only on land
 * (continentalness above LAND_MIN at the centre; on an arc, ARC_LAND_MIN). The mean
 * distance from land to the nearest centre is about 3000 blocks (the user;
 * VolcanoDiag measures it), very uneven: several along an arc, none for many
 * kilometres inland.
 *
 * WHAT (the mix of TECTONICS-PLAN.md, by setting):
 *   CONE_FIELD  a field of 3-12 cinder cones, 10-45 base blocks tall, steep
 *               (about 30 degrees), a crater each; most volcanoes on Earth;
 *   STRATO      a tall concave cone, 60-140 base blocks over its base, a
 *               summit crater, radial gullies the older it is;
 *   SHIELD      a broad dome, 20-55 tall and 20+ times as wide, a pit crater;
 *   CALDERA     a collapsed volcano: a low ring 250-1000 blocks across round
 *               a flat floor below the land outside (it holds a lake), now
 *               and then a resurgent dome inside.
 * Activity: ACTIVE_SHARE active (sharp, crater open; lava is step 5), the
 * rest dormant or extinct, lower and more gullied the older (age 0 .. 1).
 *
 * HOW THE GROUND TAKES THEM. heightAt gives what a volcano adds (base blocks,
 * negative in a caldera's floor); RegionGenerator adds it to every node after
 * the erosion (so rivers and crater lakes form on it) and PlateWorld.edgeHeight
 * to the ring, and Region.smoothHeight adds the part finer than the node grid
 * (rims, craters, small cones).
 */
public final class Volcanoes {
    public static final int CONE_FIELD = 1, STRATO = 2, SHIELD = 3, CALDERA = 4,
        /** A meteorite impact crater (not a volcano; kept here for the ground, the map and the lists: see IMPACT_ notes below). */
        IMPACT = 5;
    /** What an impact's meteorite was (Volcano.metal): ordinary chondrite (stony), carbonaceous chondrite, achondrite, iron, stony-iron. */
    public static final int METAL_STONY = 0, METAL_CARBON = 1, METAL_ACHONDRITE = 2, METAL_IRON = 3, METAL_STONY_IRON = 4;
    public static final String[] METAL_NAMES = {"stony", "carbonaceous", "achondrite", "iron", "stony-iron"};

    /** Candidate cell, nodes (1024 blocks at xz scale 1). */
    static final int CELL = 64;
    /** Farthest a volcano reaches from its centre, nodes (caldera of the largest ring). */
    static final double REACH = 140;
    /** Centres only where continentalness is at least this. */
    static final double LAND_MIN = 0.12;
    /** Chances per cell: background, and at full strength of arc, rift, hotspot. */
    static final double P_BACKGROUND = 0.055, P_ARC = 1.0, P_RIFT = 0.45, P_HOTSPOT = 0.8, P_COLLISION = 0.4;
    /** Spots tried per candidate cell; the one most likely to hold a volcano is kept (the user, 2026-12-03: too few on island chains and near boundaries). */
    static final int TRIES = 6;
    /** Island arcs: a centre may stand on land this low (small islands the volcano itself raises). */
    static final double ARC_LAND_MIN = -0.08;
    /** Hotspots: grid (nodes), chance per grid cell, radius of the plume's cluster (nodes). */
    static final double HOT_GRID = 1400, HOT_CHANCE = 0.35, HOT_R = 70;
    static final double ACTIVE_SHARE = 0.15;
    /** Active share of volcanoes a plate's interior made (hotspots, background). */
    static final double ACTIVE_SHARE_INTERIOR = 0.04;
    /**
     * Salts of the draws of a volcano's kind and of its activity and age: every world's mix of them reshuffled
     * (the user, 2026-12-15: "change around how the seed determines volcano types and age until 389 119 -103
     * is an active strato volcano instead of a shield", seed -1822366106; the first salts that do).
     */
    static final long KIND_SALT = 6, AGE_SALT = 3;
    /** The share of volcanoes kept (the user, 2026-12-13: "make volcanoes 20% rarer"; impacts are apart). */
    static final double KEEP = 0.8;
    /** Natural ground mixed into a volcano's rock (Volcano.naturalShare): from this share of the way out, up to this share of the blocks. */
    static final double MIX_FROM = 0.3, MIX_MAX = 0.85;

    /** One edifice: a cone of a field, a stratovolcano, a shield or a caldera. */
    public static final class Volcano {
        public final int kind;
        /** Centre (global node coordinates), height (base blocks), radius (nodes). */
        public final double x, z, height, radius;
        /** Crater: radius as a share of the radius, depth (base blocks). */
        final double craterShare, craterDepth;
        /** 0 active .. 1 long extinct. */
        public final double age;
        public final boolean active;
        /** Caldera: floor below the land outside (base blocks, negative), resurgent dome height (0 none). */
        final double floor, dome;
        /** Impact: what the meteorite was (METAL_ codes); set before it is shared. */
        public int metal;
        /** Impact: a complex crater (flat floor, central peak, slumped walls), not a simple bowl. */
        public boolean complex() {
            return kind == IMPACT && radius * BLOCKS_PER_NODE >= IMPACT_COMPLEX_R;
        }
        /** Shape seed: lobes, gullies. */
        final long h;
        /** Shrunk to fit a small island (rawVolcanoes): sits on the ground as it is (no raise: node-coarse, square at this size). */
        boolean fitted;
        /** The centre it belongs to (a field's cones share one). */
        public final long centre;

        Volcano(int kind, double x, double z, double height, double radius, double craterShare, double craterDepth,
                double age, boolean active, double floor, double dome, long h, long centre) {
            this.kind = kind; this.x = x; this.z = z; this.height = height; this.radius = radius;
            this.craterShare = craterShare; this.craterDepth = craterDepth; this.age = age; this.active = active;
            this.floor = floor; this.dome = dome; this.h = h; this.centre = centre;
        }

        /** Caldera: the level its floor is flattened to before the floor is added (base blocks; NaN until Volcanoes.levelOf). */
        volatile double level = Double.NaN;
        /** Impact: the sediment on its floor (base blocks; NaN until Volcanoes.fillOf). */
        volatile double fill = Double.NaN;
        /** The ground at its middle (base blocks; NaN until Volcanoes.centreLevel). */
        volatile double centreLevel = Double.NaN;
        /** Mean ground on its foot ring (Volcanoes.islandFloor; NaN until computed). */
        volatile double footLevel = Double.NaN;

        /** The volcanoes it was made by (for the ground round it, terrainMul); set before it is shared. */
        Volcanoes src;
        /** Per direction (FOOT_DIRS round the circle): how much further than its radius the foot reaches (terrainMul). */
        private volatile float[] footMul;

        /** Distance from the centre in radii at (gx, gz) for the edifice's shape (height, caldera floor): two lobes of its own, otherwise round. */
        double rrShape(double gx, double gz) {
            double dx = gx - x, dz = gz - z, th = Math.atan2(dz, dx);
            double lobe = 1.0 + (kind == IMPACT ? 0.3 : 1) * (0.07 * Math.cos(2 * th + 6.283 * Hash.unit(h)) + 0.05 * Math.cos(3 * th + 6.283 * Hash.unit(Hash.mix(h))));   // craters are round
            return Math.hypot(dx, dz) / (radius * lobe);
        }

        /**
         * Distance from the centre in radii at (gx, gz) for how the volcano
         * mixes into the land round it (its rock, its warmth, what counts as on
         * the cone), not its height (rrShape): from about a quarter of the way
         * out a ragged foot (the user, 2026-12-04: "the edges of volcanoes where
         * they connect with terrain should be less smooth, and more rugged";
         * then: "I didnt mean in height, only in how they mix together, their
         * height looked fine"). It reaches further down low ground and stops
         * short against high ground (terrainMul), with spurs about a third of
         * the radius wide (ROUGH_BIG), a frayed edge (ROUGH_FINE, 1-2 nodes)
         * and a speckle a few blocks across (ROUGH_SPECK), so rock and soil
         * interleave where they meet. The summit and crater stay as they were.
         */
        double rr(double gx, double gz) {
            double dx = gx - x, dz = gz - z, th = Math.atan2(dz, dx);
            double rr0 = rrShape(gx, gz);
            if (kind == IMPACT) return rr0;                          // a crater's edge is its own: no foot
            double w = smoothstep(0.25, 0.8, kind == CALDERA ? rr0 / CALDERA_OUT : rr0);
            if (w <= 0) return rr0;
            double big = Noise.fbm(h ^ 0x52554747L, gx * 3.0 / radius, gz * 3.0 / radius, 3);
            double fine = Noise.fbm(h ^ 0x46524159L, gx * 0.6, gz * 0.6, 2);
            double speck = Noise.fbm(h ^ 0x5350454BL, gx * 6.0, gz * 6.0, 1);
            double k = terrainMul(th) * (1 + ROUGH_BIG * big + ROUGH_FINE * fine + ROUGH_SPECK * speck);
            k = Math.max(1 / ROUGH_MAX, Math.min(ROUGH_MAX, k));
            return rr0 / (1 + w * (k - 1));
        }

        /** How far the foot reaches in direction th, 1 / FOOT_MUL_MAX .. FOOT_MUL_MAX: further where the ground round it is lower than its mean. */
        private double terrainMul(double th) {
            float[] m = footMul;
            if (m == null) footMul = m = src == null ? null : src.footOf(this);
            if (m == null) return 1;
            double a = (th / (2 * Math.PI) + 1) * FOOT_DIRS, f = a - Math.floor(a);
            int i = (int) Math.floor(a) % FOOT_DIRS;
            return m[i] + (m[(i + 1) % FOOT_DIRS] - m[i]) * f;
        }

        /**
         * Surface rock at (gx, gz) (ColumnPatch.ROCK_ codes, 0 none): bare where
         * the volcano is young or too steep and high for soil, soil and plants
         * back as it ages.
         *   cinder cones: cinders (scoria, ash) while young, patchy as they age;
         *   stratovolcanoes: andesite scree on the upper cone, tuff round the
         *       crater, (their fresh basalt flows: LavaFlows);
         *   shields: basalt round the summit (flows: LavaFlows);
         *   calderas: tuff in the wall;
         *   an active crater's floor: magma.
         */
        int rockAt(double gx, double gz) {
            double rr = rr(gx, gz);
            // Patches of bare rock and soil about 6-12 blocks across, finer at the edges (about 50 until 2026-12-03;
            // the user: on old volcanoes turning green "the blobs are too big ... much smaller for a more mixed composition").
            double n = Noise.fbm(h ^ 0x524F434BL, gx * 1.6, gz * 1.6, 3);
            switch (kind) {
                case STRATO: {
                    if (rr >= 1) return 0;
                    double c = craterShare;
                    if (active && rr < 0.8 * c) return ColumnPatch.ROCK_MAGMA;
                    if (rr < 1.6 * c) return ColumnPatch.ROCK_TUFF;
                    if (rr < 0.22 + 0.15 * (1 - age) + 0.06 * n) return ColumnPatch.ROCK_ANDESITE;
                    return 0;
                }
                case SHIELD: {
                    if (rr >= 1) return 0;
                    double c = craterShare;
                    // Both edges mix over EDGE_BLOCKS (the user, 2026-12-04: "some shield volcanoes which have an
                    // immediate transition of terrain near their center, make it change over 10 blocks"): the
                    // summit is inside the ragged foot's calm middle (rr), so its cap was a round, sharp disc.
                    if (active && within(rr, 0.7 * c, gx, gz, 0)) return ColumnPatch.ROCK_MAGMA;
                    if (within(rr, 1.3 * c, gx, gz, 1)) return ColumnPatch.ROCK_BASALT;
                    return 0;                       // its old flows: LavaFlows, traced down the ground
                }
                case IMPACT: {
                    // Where any breccia is left under the ground the crater's age gave back (impactBand).
                    double[] b = new double[2];
                    return impactBand(gx, gz, b) && Math.round(b[1]) > Math.round(b[0]) ? ColumnPatch.ROCK_IMPACT : 0;
                }
                case CALDERA: {
                    return rr > 0.84 && rr < 1.04 + 0.04 * n ? ColumnPatch.ROCK_TUFF : 0;
                }
                default: {
                    if (rr >= 1.05) return 0;
                    if (active && rr < 0.8 * craterShare) return ColumnPatch.ROCK_MAGMA;
                    return n > 1.4 * age - 0.5 ? ColumnPatch.ROCK_CINDER : 0;
                }
            }
        }

        /**
         * The share of the blocks of a column of rock `code` at (gx, gz) left as the ground
         * was (ColumnPatch.rockMix; the user, 2026-12-13: "right now volcanoes either make a
         * column entirely volcano terrain, or not, make it be mixed, with more natural terrain
         * mixing in as we go farther from the center of a volcano"): none in the middle
         * (MIX_FROM of the way out to where the rock ends), rising to MIX_MAX at that end.
         * None on an active crater's magma or a caldera's wall.
         */
        double naturalShare(double gx, double gz, int code) {
            if (code == ColumnPatch.ROCK_MAGMA || kind == CALDERA || kind == IMPACT) return 0;
            double edge = switch (kind) {
                case STRATO -> 0.28 + 0.15 * (1 - age);
                case SHIELD -> 1.3 * craterShare + EDGE_BLOCKS / (radius * BLOCKS_PER_NODE);
                default -> 1.05;
            };
            double t = Math.max(0, Math.min(1, (rr(gx, gz) / edge - MIX_FROM) / (1 - MIX_FROM)));
            return MIX_MAX * t * t * (3 - 2 * t);
        }

        /**
         * Whether (gx, gz), at share rr of the radius, is inside an edge at share
         * edge, mixed over EDGE_BLOCKS across it: patches of either side, about 3 to
         * 8 blocks, with single columns at the finest, thinning out across the band.
         */
        private boolean within(double rr, double edge, double gx, double gz, int salt) {
            double band = EDGE_BLOCKS / (radius * BLOCKS_PER_NODE);
            double t = (rr - edge) / band;                                  // -0.5 .. 0.5 across the band
            if (t <= -0.5) return true;
            if (t >= 0.5) return false;
            double n = 0.65 * Noise.fbm(h ^ (0x45444745L + salt), gx * 2.5, gz * 2.5, 2) + 0.35 * Noise.fbm(h ^ (0x53504543L + salt), gx * 9.0, gz * 9.0, 1);
            return t < Math.max(-0.5, Math.min(0.5, 1.8 * n));
        }

        /**
         * An impact's breccia in the column at (gx, gz) (the user, 2026-12-05: "a colum can be
         * a mix"; before, a column was 3 blocks of breccia or none): out[0] the blocks of
         * ordinary ground left on top, out[1] how far down the breccia reaches (blocks under
         * the top, exclusive); false outside the crater's reach.
         * Reach: IMPACT_BAND_MIN .. IMPACT_BAND_MAX deep where the meteorite struck (within
         * IMPACT_HIT of the radius; deeper the bigger the crater, on a log scale of its size),
         * dropping fast to half that by IMPACT_HALF, then easing to 1 block at the end of the
         * ejecta (IMPACT_OUT). Ground on top: up to IMPACT_RECLAIM blocks by age (soil and
         * plants coming back; a 1-block edge is gone on an old crater), and more out on the
         * ejecta, which a young crater already loses in patches at its outer edge. Both vary
         * smoothly from column to column with noise (patches about 6-12 blocks across, finer
         * at the edges, as rockAt's were): some columns keep more of the breccia, some less.
         */
        boolean impactBand(double gx, double gz, double[] out) {
            double rr = rrShape(gx, gz);
            if (rr >= IMPACT_OUT) return false;
            double rb = radius * BLOCKS_PER_NODE;
            double size = Math.max(0, Math.min(1, Math.log(rb / IMPACT_MIN_R) / Math.log(IMPACT_MAX_R / IMPACT_MIN_R)));
            double deep = IMPACT_BAND_MIN + (IMPACT_BAND_MAX - IMPACT_BAND_MIN) * size;
            double reach;
            if (rr <= IMPACT_HIT) reach = deep;
            else if (rr < IMPACT_HALF) reach = deep * (1 - 0.5 * smoothstep(IMPACT_HIT, IMPACT_HALF, rr));
            else reach = 1 + (0.5 * deep - 1) * Math.pow(1 - (rr - IMPACT_HALF) / (IMPACT_OUT - IMPACT_HALF), 1.6);
            double n = Noise.fbm(h ^ 0x524F434BL, gx * 1.6, gz * 1.6, 3);           // about -1 .. 1
            double m = Noise.fbm(h ^ 0x42414E44L, gx * 1.1, gz * 1.1, 2);
            double out1 = Math.max(0, (rr - 1) / (IMPACT_OUT - 1));                 // 0 at the rim, 1 at the ejecta's end
            double give = Math.min(1.4, age + 0.9 * out1 * out1);                   // how much of the top has come back
            out[0] = Math.max(0, IMPACT_RECLAIM * give * (1 - 0.9 * n));
            out[1] = Math.max(1, reach * (1 + 0.2 * m));
            // Under the crater's sediment the breccia starts that much deeper (the sediment is ground).
            if (rr < 1) {
                double sed = Math.max(0, sedimentTop() - rawCrater(gx, gz, rr));
                out[0] += sed;
                out[1] += sed;
            }
            // The central peak's rise over the floor here (base blocks; heightAt's dome term), for
            // surface to take the breccia that much deeper: its bottom then lies under the floor's,
            // deepest at the centre, however high the peak stands (the user, 2026-12-07: "the center
            // of the impact has always got to be the place where the meteor material reaches deeper").
            if (out.length > 2) {
                double q = rr / IMPACT_PEAK;
                out[2] = complex() && dome > 0 && rr < 1 && q < 2.5
                    ? dome * StrictMath.exp(-q * q * 1.6) * (1 + 0.35 * Noise.fbm(h ^ 0x5045414BL, gx * 1.5, gz * 1.5, 2)) : 0;
            }
            return true;
        }

        /** Caldera: how much the ground at (gx, gz) is flattened to its level, 0 .. 1 (1 inside the wall). */
        double flatWeight(double gx, double gz) {
            if (kind == IMPACT) {
                // The crater's floor and walls stand on the level of the ground it struck
                // (Volcanoes.levelOf), so nothing of the land's shape is left inside it.
                double rr = rrShape(gx, gz);
                return rr >= 1 ? 0 : 1 - smoothstep(0.72, 0.97, rr);
            }
            if (kind != CALDERA) return 0;
            double dx = gx - x, dz = gz - z, r = Math.hypot(dx, dz);
            if (r >= radius * 1.12) return 0;
            return 1 - smoothstep(0.84, 0.95, rrShape(gx, gz));
        }

        /** An impact's crater inside its rim (rr < 1) as it was blasted, before any sediment (base blocks). */
        double rawCrater(double gx, double gz, double rr) {
            if (!complex()) return height - (height + craterDepth) * (1 - Math.pow(rr, 2.4));   // a bowl: the rim at height, the bottom craterDepth under the level
            // Complex: a flat, hummocky floor, walls slumped into terraces, a central peak.
            double wt = smoothstep(IMPACT_FLOOR, 1.0, rr);
            double tq = wt * IMPACT_TERRACES, step = Math.floor(tq);
            wt = 0.45 * wt + 0.55 * (step + smoothstep(0.55, 1.0, tq - step)) / IMPACT_TERRACES;
            double z = -craterDepth + (height + craterDepth) * wt;
            z += 2.0 * Noise.fbm(h ^ 0x464C4F52L, gx / 2.5, gz / 2.5, 2) * (1 - wt);
            if (dome > 0) {
                double q = rr / IMPACT_PEAK;
                if (q < 2.5) z += dome * StrictMath.exp(-q * q * 1.6) * (1 + 0.35 * Noise.fbm(h ^ 0x5045414BL, gx * 1.5, gz * 1.5, 2));
            }
            return z;
        }

        /** Impact: the top of the sediment on its floor (base blocks from its level; Volcanoes.fillOf). */
        double sedimentTop() {
            return -craterDepth + (src == null ? 0 : src.fillOf(this));
        }

        /** Impact: how deep it is today, rim to sediment (base blocks). */
        public double depthToday() {
            return height - sedimentTop();
        }

        /** What this edifice adds at (gx, gz), base blocks (0 outside, negative on a caldera floor). */
        public double heightAt(double gx, double gz) {
            double dx = gx - x, dz = gz - z, r = Math.hypot(dx, dz);
            if (r >= shapeReach()) return 0;
            double th = Math.atan2(dz, dx);
            // Not round: two lobes of the volcano's own (its mixing into the land is ragged: rr).
            double rr = rrShape(gx, gz);
            switch (kind) {
                case STRATO: {
                    if (rr >= 1) return 0;
                    double c = craterShare, z = height * Math.pow(1 - rr, 2.0);
                    if (rr < c) z = height * (1 - c) * (1 - c) - craterDepth * (1 - (rr / c) * (rr / c));
                    // Gullies cut a share of the cone's own height (never below its foot), none at the summit.
                    return z * (1 - gullies(th, rr) * (0.12 + 0.3 * age) * smoothstep(0.08, 0.35, rr));
                }
                case SHIELD: {
                    if (rr >= 1) return 0;
                    double c = craterShare, z = height * Math.pow(1 - rr * rr, 1.3);
                    if (rr < c) z = height * Math.pow(1 - c * c, 1.3) - craterDepth * (1 - (rr / c) * (rr / c));
                    return z * (1 - gullies(th, rr) * (0.04 + 0.12 * age) * smoothstep(0.1, 0.4, rr));
                }
                case IMPACT: {
                    if (rr >= IMPACT_OUT) return 0;
                    if (rr >= 1) {
                        // The ejecta blanket: thickest at the rim, thinning as 1 / r^3.
                        double e = Math.pow(IMPACT_OUT, -3);
                        return height * (Math.pow(rr, -3) - e) / (1 - e) * (1 + 0.25 * Noise.fbm(h ^ 0x454A4543L, gx / 3.0, gz / 3.0, 2));
                    }
                    // The sediment washed in since it struck fills the bottom flat (Volcanoes.fillOf).
                    return Math.max(rawCrater(gx, gz, rr), sedimentTop());
                }
                case CALDERA: {
                    double out = CALDERA_OUT;
                    if (rr >= out) return 0;
                    if (rr >= 1) return height * Math.pow((out - rr) / (out - 1), 1.4) * (1 - 0.3 * gullies(th, rr) * age);
                    double wall = 0.14;                                         // inner wall, share of the radius
                    double f = floor + 3.0 * Noise.fbm(h, gx / 6.0, gz / 6.0, 2);
                    if (dome > 0) {
                        double q = rr / 0.32;
                        if (q < 1) f += dome * (1 - q * q) * (1 - q * q);
                    }
                    double t = smoothstep(1 - wall, 1.0, rr);
                    return f + (height - f) * t * t;
                }
                default: {                                                      // a cinder cone
                    if (rr >= 1.12) return 0;
                    double c = craterShare, t = 1 - rr;
                    // Straight flanks (about 30 degrees) easing out at the toe, with a
                    // short apron of ash just past the radius.
                    double z = height * Math.min(1.0, Math.max(0, t) / (1 - c)) * smoothstep(-0.12, 0.2, t);
                    if (rr < c) z = height - craterDepth * (1 - (rr / c) * (rr / c));
                    return z * (1 - 0.25 * age);
                }
            }
        }

        /** Radial gullies, 0 .. 1: a few waves round the cone, drifting with distance (continuous round the circle). */
        private double gullies(double th, double rr) {
            double g = 0;
            for (int k = 0; k < 3; k++) {
                long hk = Hash.mix(h + 11 + k);
                int m = 9 + 7 * k + (int) (5 * Hash.unit(hk));
                g += Math.cos(m * th + 6.283 * Hash.unit(Hash.mix(hk)) + 3.0 * rr * (Hash.unit(Hash.mix(hk + 1)) - 0.5));
            }
            g = g / 3.0;
            return g * g;                                                     // narrow gullies, broad spurs
        }

        /** Outermost reach from the centre, nodes, of anything it does (its ragged mixing, rr, included). */
        public double reach() {
            if (kind == IMPACT) return shapeReach();                   // no ragged foot (rr)
            return shapeReach() * 1.12 * ROUGH_MAX;
        }

        /** Outermost reach of its ground (heightAt, rrShape), nodes. */
        public double shapeReach() {
            if (kind == IMPACT) return radius * IMPACT_OUT * 1.04;
            return (kind == CALDERA ? radius * CALDERA_OUT : radius) * 1.26;           // lobes up to 1.12, cinder aprons to 1.12
        }
    }

    /** Rock edges near a shield's summit (Volcano.within) mix over this many blocks. Radii are in nodes of BLOCKS_PER_NODE blocks (xz scale 1). */
    static final double EDGE_BLOCKS = 10, BLOCKS_PER_NODE = 16;

    /** The ragged foot (Volcano.rr): spurs and fraying (shares of the radius, times fbm), the most it stretches or shrinks. */
    static final double ROUGH_BIG = 0.45, ROUGH_FINE = 0.16, ROUGH_SPECK = 0.08, ROUGH_MAX = 1.6;
    /** The foot follows the ground: directions round a volcano, how strongly a direction's ground under the mean stretches it (per base block, over the height). */
    static final int FOOT_DIRS = 32;
    static final double FOOT_PULL = 1.6, FOOT_MUL_MAX = 1.4;

    /**
     * A volcano's foot per direction (Volcano.terrainMul): the eroded ground
     * (PlateWorld.blendedBase, global) at 0.9 of its outer radius in FOOT_DIRS
     * directions; where it lies under their mean the foot reaches further
     * (lava runs down the valleys), where above, less (buried by the hills),
     * by FOOT_PULL x the difference over its height, smoothed once round the
     * circle. Null without a world (diagnostics).
     */
    float[] footOf(Volcano v) {
        if (pw == null) return null;
        double out = (v.kind == CALDERA ? CALDERA_OUT : 1) * v.radius * 0.9, mean = 0;
        double[] g = new double[FOOT_DIRS];
        for (int k = 0; k < FOOT_DIRS; k++) {
            double a = 2 * Math.PI * k / FOOT_DIRS;
            g[k] = pw.blendedBase(Math.round(v.x - 0.5 + Math.cos(a) * out), Math.round(v.z - 0.5 + Math.sin(a) * out));
            mean += g[k] / FOOT_DIRS;
        }
        float[] m = new float[FOOT_DIRS];
        double scale = Math.max(20, v.height);
        for (int k = 0; k < FOOT_DIRS; k++) {
            double d = 0.25 * g[(k + FOOT_DIRS - 1) % FOOT_DIRS] + 0.5 * g[k] + 0.25 * g[(k + 1) % FOOT_DIRS];
            m[k] = (float) Math.max(1 / FOOT_MUL_MAX, Math.min(FOOT_MUL_MAX, 1 + FOOT_PULL * (mean - d) / scale));
        }
        return m;
    }

    /**
     * Meteorite impacts (the user, 2026-12-05: "add meteor impacts, like volcanoes they can
     * be young or old and at varying sizes, although these should have equaly likelyhood of
     * being anywhere / about the same rarity as volcanoes, and can spread differing metal
     * compositions"). IMPACT_CHANCE per candidate cell anywhere, land or sea (volcanoes come
     * to about 0.13 per cell of land; 0.12 until the user asked for half as many, 2026-12-05). Rim radius IMPACT_MIN_R .. IMPACT_MAX_R blocks, small
     * ones far commoner (N(>r) ~ r^-1.5). Under IMPACT_COMPLEX_R a simple bowl, about a fifth
     * as deep as it is wide, with a raised rim; from it a complex crater: a flat floor out to
     * IMPACT_FLOOR of the radius, walls slumped into IMPACT_TERRACES terraces, a central peak.
     * Ejecta round it out to IMPACT_OUT radii. Age 0 .. 1, any: older ones shallower, their
     * rims worn down, their rock under soil. The meteorite (Volcano.metal), by how often each
     * kind falls: METAL_SHARES.
     */
    static final double IMPACT_CHANCE = 0.06, IMPACT_MIN_R = 35, IMPACT_MAX_R = 880, IMPACT_COMPLEX_R = 110;

    static final double IMPACT_OUT = 2.5, IMPACT_FLOOR = 0.55, IMPACT_TERRACES = 3, IMPACT_PEAK = 0.15;
    /** The breccia under an impact (Volcano.impactBand): blocks deep where it struck (smallest .. largest crater), out to this share of the radius, half that by IMPACT_HALF; ground given back on top by age. */
    static final double IMPACT_BAND_MIN = 5, IMPACT_BAND_MAX = 20, IMPACT_HIT = 0.1, IMPACT_HALF = 0.28, IMPACT_RECLAIM = 5;
    /** Stony (ordinary chondrites), carbonaceous, achondrite, iron, stony-iron. */
    static final double[] METAL_SHARES = {0.80, 0.04, 0.08, 0.06, 0.02};

    /**
     * Sediment in impact craters (the user, 2026-12-12, seed 4 at 3943 2188: "you should take
     * the size and age of the meteor impact and the inflow of water to determine how much
     * sediment has come in and how deep it is"). A crater is as deep as it was blasted, its
     * walls slumped by up to IMPACT_SLUMP with age, then filled flat from the bottom: the rain
     * falling inside its rim (the ejecta slopes away outside, so that is all the water it gets)
     * washes in SED_RATE base blocks over a full age where it is wettest, SED_DRY of that where
     * it is driest (wind-blown dust, the odd storm). The sediment's thickness does not grow with
     * the crater's size (more rain over more floor), so big craters stay deep for longer and
     * small old ones in wet country fill to a shallow marsh or a dry plain; never past
     * SED_SHARE of the depth. Before, every crater lost half its depth by age alone, and the
     * lake's rim rule held its floor 6 blocks under the water (RiverRasterizer.lakeRim).
     */
    static final double IMPACT_DEPTH_MAX = 90, IMPACT_SLUMP = 0.2;
    static final double SED_RATE = 50, SED_DRY = 0.2, SED_SHARE = 0.95;
    /** The rain's walk upwind (rainOf): step and reach (nodes), sea run that counts as open sea, decay over land (as ClimateModel's). */
    static final int RAIN_STEP = 12, RAIN_STEPS = 84;
    static final double RAIN_OPEN_SEA = 96, RAIN_DECAY = 616;

    /** The sediment in impact v's crater (base blocks). */
    double fillOf(Volcano v) {
        double f = v.fill;
        if (!Double.isNaN(f)) return f;
        double rain = rainOf(v);
        f = Math.min(SED_SHARE * v.craterDepth, SED_RATE * v.age * (SED_DRY + (1 - SED_DRY) * rain));
        return v.fill = f;
    }

    /**
     * How wet the country round v is, 0 .. 1: the air's moisture after the land it crossed
     * since the open sea upwind, as ClimateModel.humidity reckons it but on the plates' own
     * land and sea only (global, so every region sees the same crater; no mountains' rain
     * shadow). 0.5 without a world.
     */
    double rainOf(Volcano v) {
        if (pw == null) return 0.5;
        long gi = Math.round(v.x - 0.5), gj = Math.round(v.z - 0.5);
        int n = pw.s.regionCells;
        double ang = RegionLayout.windAngle(seed, (int) Math.floorDiv(gi, (long) n), (int) Math.floorDiv(gj, (long) n));
        double wx = StrictMath.cos(ang), wz = StrictMath.sin(ang), land = 0, seaRun = 0;
        for (int k = 1; k <= RAIN_STEPS; k++) {
            long qi = Math.round(gi - wx * RAIN_STEP * k), qj = Math.round(gj - wz * RAIN_STEP * k);
            if (pw.cont(qi, qj) <= 0) {
                seaRun += RAIN_STEP;
                if (seaRun >= RAIN_OPEN_SEA) break;
            } else {
                seaRun = 0;
                land += RAIN_STEP;
            }
        }
        return Math.exp(-land / RAIN_DECAY);
    }

    /** The impact of candidate cell (cx, cz), or null: its own dice, wherever it lands. */
    private Volcano impact(long cx, long cz) {
        long h = Hash.of(seed ^ 0x494D5041L, cx, cz);
        if (Hash.unit(h) >= IMPACT_CHANCE) return null;
        double gx = (cx + Hash.unit(Hash.mix(h + 1))) * CELL, gz = (cz + Hash.unit(Hash.mix(h + 2))) * CELL;
        double u = Hash.unit(Hash.mix(h + 3));
        double rb = Math.min(IMPACT_MAX_R, IMPACT_MIN_R * Math.pow(1 - 0.999 * u, -1 / 1.5));
        double age = Hash.unit(Hash.mix(h + 4));
        double depth, rim, peak = 0;
        // Depth as blasted (its walls slumping a little with age); the sediment washed in since
        // fills it from the bottom (fillOf).
        if (rb < IMPACT_COMPLEX_R) {
            depth = 0.36 * rb * (1 - IMPACT_SLUMP * age);
            rim = 0.07 * rb * (1 - 0.8 * age);
        } else {
            depth = Math.min(IMPACT_DEPTH_MAX, 0.36 * IMPACT_COMPLEX_R * Math.pow(rb / IMPACT_COMPLEX_R, 0.35)) * (1 - IMPACT_SLUMP * age);
            rim = Math.min(30, 0.035 * rb) * (1 - 0.75 * age);
            peak = 0.55 * depth * (1 - 0.4 * age) * (0.7 + 0.6 * Hash.unit(Hash.mix(h + 5)));
        }
        Volcano v = new Volcano(IMPACT, gx, gz, rim, rb / BLOCKS_PER_NODE, 0, depth, age, false, 0, peak, Hash.mix(h + 9), h);
        double m = Hash.unit(Hash.mix(h + 6)), acc = 0;
        for (int k = 0; k < METAL_SHARES.length; k++) { acc += METAL_SHARES[k]; if (m < acc) { v.metal = k; break; } }
        v.src = this;
        return v;
    }

    /** Of active calderas, this share has a second (dormant) cone on its floor besides the erupting one. */
    static final double CALDERA_SECOND_CONE = 0.4;

    /** A caldera's outer slope reaches this many times its rim radius. */
    static final double CALDERA_OUT = 2.2;

    final long seed;
    final Plates plates;
    /** The world, for caldera floor levels (null in diagnostics: floors then at 0). */
    final PlateWorld pw;
    private final java.util.concurrent.ConcurrentHashMap<Long, List<Volcano>> cells = new java.util.concurrent.ConcurrentHashMap<>();

    Volcanoes(long seed, Plates plates) {
        this(seed, plates, null);
    }

    Volcanoes(long seed, Plates plates, PlateWorld pw) {
        this.seed = seed;
        this.plates = plates;
        this.pw = pw;
    }

    /**
     * A caldera's floor level (base blocks): the mean eroded ground at its
     * centre and 8 points half way to the rim (PlateWorld.blendedBase, global),
     * so its floor sits about where the land inside stood, and is flat.
     */
    double levelOf(Volcano v) {
        double l = v.level;
        if (!Double.isNaN(l)) return l;
        if (pw == null) return v.level = 0;
        double sum = pw.blendedBase(Math.round(v.x - 0.5), Math.round(v.z - 0.5));
        for (int k = 0; k < 8; k++) {
            double a = k * Math.PI / 4;
            sum += pw.blendedBase(Math.round(v.x - 0.5 + Math.cos(a) * 0.5 * v.radius), Math.round(v.z - 0.5 + Math.sin(a) * 0.5 * v.radius));
        }
        if (v.kind == IMPACT) {
            // The ground it struck, at sea too. On land the bowl keeps its depth, under the sea's
            // level too, and holds a crater lake to its rim (RegionGenerator.craterLakes; the user,
            // 2026-12-05: "u shouldnt fill them with ocean biomes if inland", "make them crater lakes").
            double struck = sum / 9;
            return v.level = struck;
        }
        // Its floor (level + floor, the noise and dome on it) at least CALDERA_FLOOR_MIN over the sea:
        // on low coasts it was clamped flat at the sea's level, and read as the beach that ran
        // there before (the user, 2026-12-05: "there could be no way that after a caldera
        // colapse, the shape of the terrain inside resembles any of what is outside").
        return v.level = Math.max(Math.max(PlateWorld.VOLCANO_FLOOR, CALDERA_FLOOR_MIN - v.floor), sum / 9);
    }

    /** Lowest a caldera's floor stands over the sea (base blocks), before its noise. */
    static final double CALDERA_FLOOR_MIN = 6;

    private static void unused() {
    }

    /**
     * Everything volcanoes do at (gx, gz) among list (null: all): out[0] what
     * they add (base blocks, with the sea fade), out[1] how much the ground is
     * first flattened (calderas), out[2] to what level, out[3] what young
     * volcanoes add on land besides (raise; 0 without a world), out[4] (when there)
     * 1 if the flattening is an impact's (its floor may go under the sea: no clamp).
     */
    void sample(List<Volcano> list, double gx, double gz, double[] out) {
        double up = 0, upYoung = 0, down = 0, w = 0, level = 0, ground = Double.NaN;
        boolean impactFlat = false;
        List<Volcano> l = list != null ? list : near(gx, gz, gx, gz);
        for (Volcano v : l) {
            double r = v.reach();
            if (Math.abs(gx - v.x) > r || Math.abs(gz - v.z) > r) continue;
            double a = v.heightAt(gx, gz);
            boolean island = false;
            if (a != 0 && v.kind != CALDERA && v.kind != IMPACT && pw != null) {
                double fl = islandFloor(v);
                if (fl < ISLAND_FOOT) {
                    // An island (its foot mostly sea): the cone rises from the sea floor, a pedestal
                    // as deep as the floor under its flanks, so its summit stands its own height over
                    // the sea and its flanks run down to the floor. Inside, it replaces the ground,
                    // which on island arcs was a spike of land a node or three across (the user,
                    // 2026-12-05: "volcano islands look weird ... their shape is never the slope you
                    // would expect from a volcano (cone) it stars dropping normally than it gets
                    // suddenly thrown down to sea y": land nodes stood 35 over the sea plus the cone,
                    // the sea nodes beside them on the floor plus the cone).
                    island = true;
                    if (Double.isNaN(ground)) ground = pw.blendedBase((long) Math.floor(gx), (long) Math.floor(gz));
                    double rr = v.rrShape(gx, gz);
                    double q = rr >= 1 ? 0 : Math.pow(1 - rr, 1.5);
                    double cone = fl + a - fl * q;                       // fl < 0: the pedestal lifts it
                    double sw = 1 - smoothstep(0.7, 1.0, rr);
                    a = a + sw * (cone - (ground + a));
                }
            }
            if (a > up) up = a;
            else if (a < down) down = a;
            if (!island && !v.fitted && a > 0 && v.kind != CALDERA && v.kind != IMPACT && v.age < 1 && pw != null) {
                if (Double.isNaN(ground)) ground = pw.blendedBase((long) Math.floor(gx), (long) Math.floor(gz));
                a += raise(v, gx, gz, a, ground);
            }
            if (a > upYoung) upYoung = a;
            double f = v.flatWeight(gx, gz);
            if (f > w) { w = f; level = levelOf(v); impactFlat = v.kind == IMPACT; }
        }
        double add = up + down;
        out[0] = add;
        out[1] = w;
        out[2] = level;
        if (out.length > 3) out[3] = Math.max(upYoung, up) - up;
        if (out.length > 4) out[4] = impactFlat ? 1 : 0;
    }

    /**
     * Young volcanoes stand at their own height: what volcano v adds at (gx, gz)
     * besides its shape a over the eroded ground there (base blocks). Old ones
     * (age 1) sit on the ground as it is, their shape added to it; a new one's
     * flanks build up from the ground at its middle (centreLevel), as the lava
     * piled up there: downhill it stands higher than the ground under it, uphill
     * the hills bury its flank (the ground never goes down). Between, by age:
     *     ground + a + raise = age (ground + a) + (1 - age) max(ground, ground + a + (centre - ground) g)
     * where g is 1 out to 0.4 of the radius and fades to 0 at the foot, so the cone still
     * meets the land round it where it ends. (The user, 2026-12-05: "newer
     * volcanoes added height should be a min height guarantee ... age = 1.00
     * would be the same as the current approach".)
     */
    double raise(Volcano v, double gx, double gz, double a, double ground) {
        double out = v.kind == STRATO || v.kind == SHIELD ? 1.0 : 1.12;
        double g = 1 - smoothstep(0.4, out, v.rrShape(gx, gz));
        if (g <= 0) return 0;
        double young = Math.max(-a, (centreLevel(v) - ground) * g);
        return (1 - v.age) * young;
    }

    /** A volcano whose foot ring's mean ground is under this (base blocks) is an island: see sample. */
    static final double ISLAND_FOOT = -4;

    /** Mean eroded ground (PlateWorld.blendedBase) on volcano v's foot ring (its radius), FOOT_DIRS points. */
    double islandFloor(Volcano v) {
        double l = v.footLevel;
        if (!Double.isNaN(l)) return l;
        double sum = 0;
        for (int k = 0; k < FOOT_DIRS; k++) {
            double ang = 2 * Math.PI * k / FOOT_DIRS;
            sum += pw.blendedBase(Math.round(v.x - 0.5 + Math.cos(ang) * v.radius), Math.round(v.z - 0.5 + Math.sin(ang) * v.radius));
        }
        return v.footLevel = sum / FOOT_DIRS;
    }

    /** The eroded ground at volcano v's middle (base blocks): mean of its centre and 8 points a quarter of the way out (PlateWorld.blendedBase). */
    double centreLevel(Volcano v) {
        double l = v.centreLevel;
        if (!Double.isNaN(l)) return l;
        double sum = pw.blendedBase(Math.round(v.x - 0.5), Math.round(v.z - 0.5));
        for (int k = 0; k < 8; k++) {
            double ang = k * Math.PI / 4;
            sum += pw.blendedBase(Math.round(v.x - 0.5 + Math.cos(ang) * 0.25 * v.radius), Math.round(v.z - 0.5 + Math.sin(ang) * 0.25 * v.radius));
        }
        return v.centreLevel = Math.max(0, sum / 9);
    }

    /** Volcanoes whose reach meets the box [gi0, gi1] x [gj0, gj1] (global nodes). */
    public List<Volcano> near(double gi0, double gj0, double gi1, double gj1) {
        List<Volcano> out = new ArrayList<>();
        long c0 = (long) Math.floor((gi0 - REACH) / CELL), c1 = (long) Math.floor((gi1 + REACH) / CELL);
        long d0 = (long) Math.floor((gj0 - REACH) / CELL), d1 = (long) Math.floor((gj1 + REACH) / CELL);
        for (long cz = d0; cz <= d1; cz++) for (long cx = c0; cx <= c1; cx++) {
            for (Volcano v : cell(cx, cz)) {
                double r = v.reach();
                if (v.x + r >= gi0 && v.x - r <= gi1 && v.z + r >= gj0 && v.z - r <= gj1) out.add(v);
            }
        }
        return out;
    }

    /** What the volcanoes in list add at (gx, gz), base blocks: the highest edifice, plus any caldera floor below 0. */
    public static double heightAt(List<Volcano> list, double gx, double gz) {
        double up = 0, down = 0;
        for (Volcano v : list) {
            double r = v.reach();
            if (Math.abs(gx - v.x) > r || Math.abs(gz - v.z) > r) continue;
            double a = v.heightAt(gx, gz);
            if (a > up) up = a;
            else if (a < down) down = a;
        }
        return up + down;
    }

    /** What all volcanoes add at (gx, gz), base blocks (as heightAt of a list). */
    public double heightAt(double gx, double gz) {
        double up = 0, down = 0;
        long c0 = (long) Math.floor((gx - REACH) / CELL), c1 = (long) Math.floor((gx + REACH) / CELL);
        long d0 = (long) Math.floor((gz - REACH) / CELL), d1 = (long) Math.floor((gz + REACH) / CELL);
        for (long cz = d0; cz <= d1; cz++) for (long cx = c0; cx <= c1; cx++) {
            for (Volcano v : cell(cx, cz)) {
                double r = v.reach();
                if (Math.abs(gx - v.x) > r || Math.abs(gz - v.z) > r) continue;
                double a = v.heightAt(gx, gz);
                if (a > up) up = a;
                else if (a < down) down = a;
            }
        }
        return up + down;
    }

    // (Until 2026-12-03 volcanoes faded out with continentalness, none from -0.5, the deep-sea
    // nodes: round small arc islands, where it drops fast, cones stood tall and stopped in a
    // wall (the user: "very high but abruptly stop"). Now the whole cone stands on the sea floor.)

    /** What volcanoes add at (gx, gz), base blocks (on land and at sea alike). */
    double effective(double gx, double gz) {
        return heightAt(gx, gz);
    }

    /**
     * The volcanoes of one region as the ground takes them: their value at
     * every node (and MARGIN nodes round the region, as the B-spline reads),
     * and the part finer than the node grid (residual), which Region.smoothHeight
     * and the coast's ground (Coast.naturalAt) add to the B-spline.
     */
    static final class Field {
        static final int MARGIN = 2;
        final PlateWorld pw;
        final long gi0, gj0;
        final int n, w;
        final List<Volcano> local;
        final float[] nodes, flatW, flatL, raise, plain;
        /** The flattening at a node is an impact's (PlateWorld.withVolcano: no clamp). */
        boolean[] flatImpact;

        Field(PlateWorld pw, int rx, int rz, int n) {
            this.pw = pw;
            this.n = n;
            this.gi0 = (long) rx * n;
            this.gj0 = (long) rz * n;
            this.w = n + 2 * MARGIN;
            this.local = pw.volcanoes.near(gi0 - MARGIN - 1, gj0 - MARGIN - 1, gi0 + n + MARGIN + 1, gj0 + n + MARGIN + 1);
            if (local.isEmpty()) { nodes = flatW = flatL = raise = plain = null; flatImpact = null; return; }
            flatImpact = new boolean[w * w];
            nodes = new float[w * w];
            flatW = new float[w * w];
            flatL = new float[w * w];
            raise = new float[w * w];
            plain = new float[w * w];
            double[] o = new double[5];
            for (int j = 0; j < w; j++) for (int i = 0; i < w; i++) {
                pw.volcanoes.sample(local, gi0 + i - MARGIN + 0.5, gj0 + j - MARGIN + 0.5, o);
                nodes[j * w + i] = (float) o[0];
                flatW[j * w + i] = (float) o[1];
                flatL[j * w + i] = (float) o[2];
                raise[j * w + i] = (float) o[3];
                flatImpact[j * w + i] = o[4] > 0;
                plain[j * w + i] = (float) heightAt(local, gi0 + i - MARGIN + 0.5, gj0 + j - MARGIN + 0.5);
            }
        }

        /** Fills p.rock (ColumnPatch) for the chunk p of region r: each column's volcanic rock (Volcano.rockAt; the strongest code wins). */
        void surface(ColumnPatch p, Region r) {
            if (nodes == null) return;
            double gx0 = gi0 + r.toU(p.x0 + 0.5) + 0.5, gz0 = gj0 + r.toV(p.z0 + 0.5) + 0.5, step = 1.0 / r.cell;
            double gx1 = gx0 + p.w * step, gz1 = gz0 + p.h * step;
            List<Volcano> here = new ArrayList<>();
            for (Volcano v : local) {
                double reach = v.reach();
                if (v.x + reach >= gx0 && v.x - reach <= gx1 && v.z + reach >= gz0 && v.z - reach <= gz1) here.add(v);
            }
            if (here.isEmpty()) return;
            double[] b = new double[3];
            for (int k = 0; k < p.w * p.h; k++) {
                double gx = gx0 + (k % p.w) * step, gz = gz0 + (k / p.w) * step;
                int best = 0, skip = 0, reach = 0;
                double mix = 1;
                for (Volcano v : here) {
                    if (v.kind == IMPACT) {
                        // The impact whose breccia reaches deepest here.
                        if (!v.impactBand(gx, gz, b)) continue;
                        double rise = 0;
                        if (b[2] > 0 && pw != null) {
                            // The peak's rise in blocks: the ground with it less the ground without it.
                            double ground = pw.volcanoes.levelOf(v) + v.heightAt(gx, gz);
                            rise = Math.max(0, pw.shape(ground) - pw.shape(ground - b[2]));
                        }
                        int s = (int) Math.round(b[0]), rc = (int) Math.round(b[1] + rise);
                        if (rc <= s || rc <= reach) continue;
                        skip = s;
                        reach = rc;
                        best = Math.max(best, ColumnPatch.ROCK_IMPACT);
                    } else {
                        int c = v.rockAt(gx, gz);
                        if (c == 0) continue;
                        best = Math.max(best, c);
                        mix = Math.min(mix, v.naturalShare(gx, gz, c));    // the least mixed volcano's
                    }
                }
                p.rock[k] = (byte) best;
                p.rockMix[k] = best == 0 || best == ColumnPatch.ROCK_IMPACT ? 0 : (byte) Math.round(100 * mix);
                if (best == ColumnPatch.ROCK_IMPACT) {
                    p.rockSkip[k] = (byte) Math.min(127, skip);
                    p.rockReach[k] = (byte) Math.min(127, reach);
                }
            }
        }

        /** Region node (i, j): what volcanoes make of land ground `base` there (PlateWorld.withVolcano). */
        double apply(int i, int j, double base) {
            if (nodes == null) return base;
            int k = (j + MARGIN) * w + i + MARGIN;
            return PlateWorld.withVolcano(base, nodes[k] + raise[k], flatW[k], flatL[k], !flatImpact[k]);
        }

        /** Whether node (i, j) lies in a caldera's flattened floor (flatWeight > 0). */
        boolean inCaldera(int i, int j) {
            return nodes != null && flatW[(j + MARGIN) * w + i + MARGIN] > 0;
        }

        /** Sea node (i, j), sea ground sea (base blocks), in a caldera's floor: flattened to it as land is (PlateWorld.withVolcano). */
        double applySea(int i, int j, double sea) {
            int k = (j + MARGIN) * w + i + MARGIN;
            return PlateWorld.withVolcano(sea, nodes[k], flatW[k], flatL[k], !flatImpact[k]);
        }

        /**
         * The volcanoes' shapes alone at (gx, gz) (not an island's pedestal: that is node-coarse,
         * and taking the ground away between nodes, where the ground there is a step, cut 20-block
         * pits into islands; see plain).
         */
        private double value(double gx, double gz) {
            return heightAt(local, gx, gz);
        }

        /** The shapes alone at node (i, j) (heightAt, no pedestal), from -MARGIN: residual's coarse part. */
        double plainNode(int i, int j) {
            i = Math.max(-MARGIN, Math.min(n + MARGIN - 1, i));
            j = Math.max(-MARGIN, Math.min(n + MARGIN - 1, j));
            return plain[(j + MARGIN) * w + i + MARGIN];
        }

        /** Node (i, j)'s value, base blocks (i, j from -MARGIN). */
        double node(int i, int j) {
            if (nodes == null) return 0;
            i = Math.max(-MARGIN, Math.min(n + MARGIN - 1, i));
            j = Math.max(-MARGIN, Math.min(n + MARGIN - 1, j));
            return nodes[(j + MARGIN) * w + i + MARGIN];
        }

        /**
         * What the cones raise the ground at (gx, gz) by, final blocks (0 off them,
         * and in calderas' and impacts' flattened floors), and the age of the cone
         * that stands highest there: out = {blocks, age}. For WorldModel.mesas,
         * which steps the ground without them and puts them back (the user,
         * 2026-12-19: "mesa plateaus shouldn't be placed on top of active volcanoes").
         */
        void lift(double gx, double gz, double[] out) {
            out[0] = 0; out[1] = 1;
            if (nodes == null || pw == null) return;
            double best = 0, age = 1;
            for (Volcano v : local) {
                if (v.kind == CALDERA || v.kind == IMPACT) continue;
                double r = v.reach();
                if (Math.abs(gx - v.x) > r || Math.abs(gz - v.z) > r) continue;
                double a = v.heightAt(gx, gz);
                if (a > best) { best = a; age = v.age; }
            }
            if (best <= 0) return;
            // At the four nodes round it, blended: sample's young raise reads the ground node by node,
            // which between nodes stepped the lift by blocks (and the mesas' levels with it).
            double fx = gx - 0.5, fz = gz - 0.5;
            long i0 = (long) Math.floor(fx), j0 = (long) Math.floor(fz);
            double tx = fx - i0, tz = fz - j0, sum = 0;
            double[] o = new double[5];
            for (int b = 0; b < 2; b++) for (int a = 0; a < 2; a++) {
                long i = i0 + a, j = j0 + b;
                pw.volcanoes.sample(local, i + 0.5, j + 0.5, o);
                if (o[1] > 0) return;                         // a caldera's floor: no lift
                double base = pw.blendedBase(i, j);
                double add = Math.max(0, pw.shape(PlateWorld.withVolcano(base, o[0] + o[3], 0, 0)) - pw.shape(base));
                sum += add * (a == 0 ? 1 - tx : tx) * (b == 0 ? 1 - tz : tz);
            }
            out[0] = sum;
            out[1] = Math.max(0, Math.min(1, age));
        }

        /**
         * The fine part at node-space (u, v), final blocks, where the B-spline of
         * the nodes there is s (final blocks): the volcanoes' exact value less
         * the B-spline of their node values, scaled as the land shaping scales
         * heights near s.
         */
        double residual(double u, double v, double s) {
            if (nodes == null) return 0;
            double gx = gi0 + u + 0.5, gz = gj0 + v + 0.5;
            boolean near = false;
            for (Volcano q : local) {
                double r = q.shapeReach() + 3;
                if (Math.abs(gx - q.x) < r && Math.abs(gz - q.z) < r) { near = true; break; }
            }
            if (!near) return 0;
            double coarse = core.util.GridSpline.sample(this::plainNode, u, v);
            double d = value(gx, gz) - coarse;
            if (d == 0) return 0;
            double b = s / pw.s.yScale;
            return d * (pw.shape(b + 0.5) - pw.shape(b - 0.5));
        }
    }

    /** The volcano (or field) of candidate cell (cx, cz), cached. */
    List<Volcano> cell(long cx, long cz) {
        long key = (cx << 32) ^ (cz & 0xffffffffL);
        List<Volcano> l = cells.get(key);
        if (l == null) {
            l = build(cx, cz);
            List<Volcano> prev = cells.putIfAbsent(key, l);
            if (prev != null) l = prev;
        }
        return l;
    }

    /** Hotspot strength at (gx, gz), 0 .. 1 (the nearest plume's cluster). */
    double hotspot(double gx, double gz) {
        long hx = (long) Math.floor(gx / HOT_GRID), hz = (long) Math.floor(gz / HOT_GRID);
        double best = 0;
        for (long b = hz - 1; b <= hz + 1; b++) for (long a = hx - 1; a <= hx + 1; a++) {
            long hh = Hash.of(seed ^ 0x484F5453L, a, b);
            if (Hash.unit(hh) >= HOT_CHANCE) continue;
            double px = (a + 0.15 + 0.7 * Hash.unit(Hash.mix(hh))) * HOT_GRID, pz = (b + 0.15 + 0.7 * Hash.unit(Hash.mix(hh + 1))) * HOT_GRID;
            double d = Math.hypot(gx - px, gz - pz) / HOT_R;
            best = Math.max(best, StrictMath.exp(-d * d));
        }
        return best;
    }

    /** Setting weights at sample s: {arc, rift, collision} (0 .. 1). */
    static double[] setting(long seed, Plates p, Plates.Sample s) {
        double scale = p.sp / Plates.SPACING, d = s.boundary, arc = 0, rift = 0, collision = 0;
        if (s.conv > 0) {
            double k = Math.min(1.0, s.conv / Boundaries.FULL_CONV);
            double ocean = 1 - Math.min(Boundaries.continental(s.crust + s.noise), Boundaries.continental(s.crustOther + s.noise));
            double w = Boundaries.BELT_WIDTH * scale * (0.6 + 0.8 * k), wo = 0.5 + 0.5 * Boundaries.overrides(seed, s);
            double x0 = 0.55 * w, sg = 0.3 * w;
            double a = (d - x0) / sg, b = (-d - x0) / sg;
            arc = k * ocean * (wo * StrictMath.exp(-a * a) + (1 - wo) * StrictMath.exp(-b * b));
            // Continents colliding: scattered fields and calderas in the belt, mostly behind the suture (Anatolia, Tibet).
            double cc = Boundaries.continental(s.crust + s.noise) * Boundaries.continental(s.crustOther + s.noise);
            double c0 = (d - 0.3 * w) / (0.5 * w), c1 = (-d - 0.3 * w) / (0.5 * w);
            collision = k * cc * (wo * StrictMath.exp(-c0 * c0) + (1 - wo) * StrictMath.exp(-c1 * c1));
        } else {
            double k = Math.min(1.0, -s.conv), q = d / (3 * Boundaries.RIFT_W * scale);
            rift = k * StrictMath.exp(-q * q);
        }
        return new double[] {arc, rift, collision};
    }

    private List<Volcano> build(long cx, long cz) {
        List<Volcano> vs = buildVolcanoes(cx, cz);
        Volcano imp = impact(cx, cz);
        if (imp == null) return vs;
        List<Volcano> out = new ArrayList<>(vs);
        out.add(imp);
        return out;
    }

    /**
     * Away from converging plates volcanoes stand apart (the user, 2026-12-15, seed -1822366106 at 1799 -276:
     * "too many volcanoes ... if there isnt a convergence nearby, they should probably be spaced out a
     * little"; a shield, a stratovolcano, a caldera and a cone field there overlapped). A cell's volcano
     * that is no arc's or collision belt's (their share of its chance under SPACE_CONV) gives way to such a
     * volcano of a cell round it whose ground comes within SPACE x their reaches together (and which stays itself), the one with the
     * higher hash priority staying. Arcs and belts keep their crowds.
     */
    static final double SPACE = 0.6, SPACE_CONV = 0.3;
    /** Cells round a cell looked at for the spacing: the widest shield (about 1400 blocks) with another. */
    static final int SPACE_CELLS = 2;

    /** A cell's volcano before the spacing: its edifices, centre (nodes), reach (nodes), whether convergence made it, priority. */
    private record Raw(List<Volcano> vs, double gx, double gz, double reach, boolean conv, double pri) {}
    private final java.util.concurrent.ConcurrentHashMap<Long, Raw> raws = new java.util.concurrent.ConcurrentHashMap<>();

    private Raw raw(long cx, long cz) {
        return raws.computeIfAbsent((cx << 32) ^ (cz & 0xffffffffL), k -> rawVolcanoes(cx, cz));
    }

    private List<Volcano> buildVolcanoes(long cx, long cz) {
        return kept(cx, cz) ? raw(cx, cz).vs : List.of();
    }

    /** Whether cell (cx, cz)'s volcano stays: it gives way only to a kept one (priority rises each step, so this ends). */
    private boolean kept(long cx, long cz) {
        Raw me = raw(cx, cz);
        if (me.vs.isEmpty()) return false;
        if (me.conv) return true;
        for (long dz = -SPACE_CELLS; dz <= SPACE_CELLS; dz++) for (long dx = -SPACE_CELLS; dx <= SPACE_CELLS; dx++) {
            if (dx == 0 && dz == 0) continue;
            Raw o = raw(cx + dx, cz + dz);
            if (o.vs.isEmpty() || o.conv || o.pri <= me.pri) continue;
            if (Math.hypot(o.gx - me.gx, o.gz - me.gz) < SPACE * (o.reach + me.reach) && kept(cx + dx, cz + dz)) return false;
        }
        return true;
    }

    /** Islands: under ISLAND_R nodes of land round a spot (most ways) it is a small island; P_ISLAND more chance there. */
    static final double ISLAND_R = 48, P_ISLAND = 0.35;
    /** A volcano on a small island reaches at most ISLAND_FIT of its radius (ISLAND_VOLC_MIN nodes at least); height by the scale ^ ISLAND_HEIGHT_POW. */
    static final double ISLAND_FIT = 0.8, ISLAND_VOLC_MIN = 4, ISLAND_HEIGHT_POW = 0.6;
    /** A strato or shield shrunk under this radius (nodes) becomes one big cone. */
    static final double FIT_CONE_R = 16;
    private static final double[] ISLAND_RINGS = {2, 4, 6, 8, 12, 16, 24, 32, 40, 48};

    /**
     * How far (nodes) the land round (gx, gz) reaches, the plates' continentalness over 0: the widest ring of
     * ISLAND_RINGS with land in at least 5 of 8 ways; 0 in the sea, ISLAND_R or more on big land.
     */
    double islandRadius(double gx, double gz) {
        if (plates.sample(gx, gz, null).cont <= 0) return 0;
        double last = 1;
        for (double r : ISLAND_RINGS) {
            int land = 0;
            for (int k = 0; k < 8; k++) {
                double a = k * Math.PI / 4;
                if (plates.sample(gx + Math.cos(a) * r, gz + Math.sin(a) * r, null).cont > 0) land++;
            }
            if (land < 5) return last;
            last = r;
        }
        return ISLAND_R + 1;
    }

    private Raw rawVolcanoes(long cx, long cz) {
        Raw none = new Raw(List.of(), 0, 0, 0, false, 0);
        long h = Hash.of(seed ^ 0x564F4C43L, cx, cz);
        // TRIES spots in the cell; the one where a volcano is likeliest is kept, so
        // arcs, belts and small arc islands crossing a cell are found.
        double gx = 0, gz = 0, pa = 0, pr = 0, ph = 0, pc = 0, p = -1;
        for (int t = 0; t < TRIES; t++) {
            long ht = t == 0 ? h : Hash.mix(h + 40 + 2 * t);
            double tx = (cx + 0.1 + 0.8 * Hash.unit(ht)) * CELL, tz = (cz + 0.1 + 0.8 * Hash.unit(Hash.mix(ht))) * CELL;
            Plates.Sample s = plates.sample(tx, tz, null);
            if (s.cont < ARC_LAND_MIN) continue;
            double[] set = setting(seed, plates, s);
            double ta = P_ARC * set[0];
            // Small islands draw volcanoes (the user, 2026-12-20: "make volcanoes spawn in islands more often").
            double ti = s.cont > 0 && s.cont < LAND_MIN && islandRadius(tx, tz) < ISLAND_R ? P_ISLAND : 0;
            if (s.cont < LAND_MIN && ta < 0.3 && ti == 0) continue;         // below LAND_MIN only on an arc or an island
            double tr = P_RIFT * set[1], th = P_HOTSPOT * hotspot(tx, tz), tc = P_COLLISION * set[2];
            double tp = P_BACKGROUND + ta + tr + th + tc + ti;
            if (tp > p) { p = tp; gx = tx; gz = tz; pa = ta; pr = tr; ph = th; pc = tc; }
        }
        if (p < 0) return none;
        double u = Hash.unit(Hash.mix(h + 2));
        if (u >= p) return none;
        if (Hash.unit(Hash.mix(h ^ 0x52415245L)) >= KEEP) return none;   // KEEP of them only
        // Which setting made it, then the kind by that setting's mix.
        double pick = u;
        int source = pick < pa ? 0 : pick < pa + pr ? 1 : pick < pa + pr + ph ? 2 : pick < pa + pr + ph + pc ? 4 : pick < p - P_BACKGROUND ? 5 : 3;
        double[] mix = switch (source) {                                      // cone field, strato, shield, caldera
            case 0 -> new double[] {0.32, 0.52, 0.04, 0.12};
            case 1 -> new double[] {0.55, 0.10, 0.25, 0.10};
            case 2 -> new double[] {0.25, 0.05, 0.45, 0.25};
            case 4 -> new double[] {0.50, 0.25, 0.05, 0.20};
            // Small islands: mostly stratovolcanoes (the user, 2026-12-20: "in 3 seeds I havent found an island chain with a stratovolcano").
            case 5 -> new double[] {0.25, 0.60, 0.10, 0.05};
            default -> new double[] {0.52, 0.24, 0.14, 0.10};
        };
        double k = Hash.unit(Hash.mix(Hash.mix(h + 3) + KIND_SALT));
        int kind = k < mix[0] ? CONE_FIELD : k < mix[0] + mix[1] ? STRATO : k < mix[0] + mix[1] + mix[2] ? SHIELD : CALDERA;
        // Activity: active, dormant (age 0.15-0.5) or extinct (0.5-1).
        double a = Hash.unit(Hash.mix(Hash.mix(h + 4) + AGE_SALT));
        // In a plate's interior (no arc, rift, collision or island made it) far fewer are active (the user, 2026-12-20:
        // "make plate central active volcanoes even less likely").
        boolean active = a < (source == 2 || source == 3 ? ACTIVE_SHARE_INTERIOR : ACTIVE_SHARE);
        double ag = Hash.unit(Hash.mix(Hash.mix(h + 5) + AGE_SALT));
        double age = active ? 0.05 * ag : a < 0.5 ? 0.15 + 0.35 * ag : 0.5 + 0.5 * ag;
        double v1 = Hash.unit(Hash.mix(h + 6)), v2 = Hash.unit(Hash.mix(h + 7)), v3 = Hash.unit(Hash.mix(h + 8));
        List<Volcano> out = new ArrayList<>();
        switch (kind) {
            case STRATO -> {
                // 100-210 base blocks (60-140 until 2026-12-03; the user: "volcanos also seem quite short"), steeper: radius 3.8-5 x height.
                double hgt = (100 + 110 * Math.pow(v1, 0.8)) * (1 - 0.3 * age);
                double r = hgt * (3.8 + 1.2 * v2) / 16.0;
                out.add(new Volcano(STRATO, gx, gz, hgt, r, 0.05 + 0.02 * v3, 0.12 * hgt * (1 - 0.8 * age), age, active, 0, 0, Hash.mix(h + 9), h));
            }
            case SHIELD -> {
                double hgt = (35 + 50 * v1) * (1 - 0.25 * age);
                double r = hgt * (15 + 6 * v2) / 16.0;
                out.add(new Volcano(SHIELD, gx, gz, hgt, r, 0.035 + 0.02 * v3, 0.08 * hgt * (1 - 0.7 * age), age, active, 0, 0, Hash.mix(h + 9), h));
            }
            case CALDERA -> {
                double rim = (250 + 750 * v1 * v1) / 32.0;                      // radius, nodes: 250-1000 blocks across
                double hgt = (40 + 50 * v2) * (1 - 0.3 * age);
                double floor = -(0.15 + 0.25 * v3) * hgt;
                double dome = Hash.unit(Hash.mix(h + 10)) < 0.3 ? (0.6 + 0.6 * Hash.unit(Hash.mix(h + 11))) * hgt : 0;
                out.add(new Volcano(CALDERA, gx, gz, hgt, rim, 0, 0, age, active, floor, dome, Hash.mix(h + 9), h));
                // An active caldera erupts inside (the user, 2026-12-19: "rename young calderas to active
                // calderas and let them have eruptions inside"): a new cinder cone on its floor with a lava
                // lake in its crater, as other active cones (LavaFlows), and sometimes a second, dormant one.
                // Off the resurgent dome, well inside the wall; small enough to stand on the floor.
                if (active) {
                    int cones = Hash.unit(Hash.mix(h + 12)) < CALDERA_SECOND_CONE ? 2 : 1;
                    for (int q = 0; q < cones; q++) {
                        long hq = Hash.of(h, 0x43414C43L, q);
                        double ang = 6.283 * Hash.unit(hq) + q * Math.PI;
                        double dd = rim * ((dome > 0 ? 0.42 : 0.15) + 0.2 * Hash.unit(Hash.mix(hq)));
                        double ca = q == 0 ? 0.02 : 0.15 + 0.15 * Hash.unit(Hash.mix(hq + 2));
                        double spread = 1.8 + 0.5 * Hash.unit(Hash.mix(hq + 3));
                        double ch = Math.min(15 + 25 * Hash.unit(Hash.mix(hq + 1)), (0.8 - dd / rim - 0.05) * rim * 16.0 / (spread * (1 + 0.6 * ca) * 1.12));
                        if (ch < 8) continue;
                        double cr = ch * spread / 16.0 * (1 + 0.6 * ca);
                        out.add(new Volcano(CONE_FIELD, gx + Math.cos(ang) * dd, gz + Math.sin(ang) * dd, ch, cr,
                            0.3 + 0.1 * Hash.unit(Hash.mix(hq + 4)), 0.4 * ch * (1 - 0.9 * ca), ca, q == 0, 0, 0, Hash.mix(hq + 5), h));
                    }
                }
            }
            default -> {
                // A field: 3-12 cones within 15-40 nodes, most small (heights skewed low).
                int count = 3 + (int) (10 * v1 * v1);
                double fr = 15 + 25 * v2;
                for (int q = 0; q < count; q++) {
                    long hq = Hash.of(h, 0x434F4E45L, q);
                    double ang = 6.283 * Hash.unit(hq), dd = fr * Math.sqrt(Hash.unit(Hash.mix(hq)));
                    double hgt = 15 + 45 * Math.pow(Hash.unit(Hash.mix(hq + 1)), 2.0);
                    // Cones of one field differ in age; one in ACTIVE_SHARE of fields has an active cone.
                    // The other cones of an active field are dormant (from 0.15), not under 0.1: the map called them active though only cone 0 has lava (the user, 2026-12-06).
                    double ca = active && q == 0 ? 0.02 : Math.min(1, (active ? 0.15 : age) + 0.3 * Hash.unit(Hash.mix(hq + 2)));
                    double r = hgt * (1.8 + 0.5 * Hash.unit(Hash.mix(hq + 3))) / 16.0 * (1 + 0.6 * ca);
                    out.add(new Volcano(CONE_FIELD, gx + Math.cos(ang) * dd, gz + Math.sin(ang) * dd, hgt, r,
                        0.3 + 0.1 * Hash.unit(Hash.mix(hq + 4)), 0.4 * hgt * (1 - 0.9 * ca), ca, active && q == 0, 0, 0, Hash.mix(hq + 5), h));
                }
            }
        }
        // On a small island the volcano fits it: the whole edifice (a field's spread too) scaled down to
        // ISLAND_FIT of the island's radius, never under ISLAND_VOLC_MIN (a centre in the sea, on an arc: a
        // small volcanic islet), height by ISLAND_HEIGHT_POW of the scale so small ones stay steep (the user,
        // 2026-12-20: "volcanoes look too circular (particularly on island chains) ... volcano islands are 10x
        // bigger than most other islands in the island chain").
        double isl = islandRadius(gx, gz);
        if (isl < ISLAND_R) {
            double whole = 0;
            for (Volcano v : out) whole = Math.max(whole, Math.hypot(v.x - gx, v.z - gz) + v.radius);
            double target = Math.max(ISLAND_VOLC_MIN, ISLAND_FIT * isl);
            // A strato keeps its shape (FIT_CONE_R at least), making its island somewhat bigger: shrunk to the island,
            // nearly every one became a plain cone (the user, 2026-12-20: "in 3 seeds I havent found an island chain
            // with a stratovolcano").
            if (out.size() == 1 && out.get(0).kind == STRATO) target = Math.max(target, FIT_CONE_R);
            if (whole > target) {
                double f = target / whole, fh = Math.pow(f, ISLAND_HEIGHT_POW);
                List<Volcano> small = new ArrayList<>();
                for (Volcano v : out) {
                    double hs = v.height * fh, rs = v.radius * f;
                    if ((v.kind == STRATO || v.kind == SHIELD) && rs < FIT_CONE_R)
                        // Too small for a strato's or shield's shape (square at this size): one big cone.
                        small.add(new Volcano(CONE_FIELD, v.x, v.z, hs, rs, 0.12 + 0.06 * Hash.unit(Hash.mix(v.h + 1)),
                            0.25 * hs * (1 - 0.9 * v.age), v.age, v.active, 0, 0, v.h, v.centre));
                    else
                        small.add(new Volcano(v.kind, gx + (v.x - gx) * f, gz + (v.z - gz) * f, hs, rs, v.craterShare,
                            v.craterDepth * fh, v.age, v.active, v.floor * fh, v.dome * fh, v.h, v.centre));
                }
                for (Volcano v : small) v.fitted = true;
                out = small;
            }
        }
        for (Volcano v : out) v.src = this;
        double reach = 0;
        for (Volcano v : out) reach = Math.max(reach, Math.hypot(v.x - gx, v.z - gz) + v.radius);
        return new Raw(out, gx, gz, reach, pa + pc >= SPACE_CONV * p, Hash.unit(Hash.mix(h ^ 0x53504143L)));
    }
}
