package core.terrain;

import static core.util.Noise.smoothstep;

import core.rivers.FlowField;
import core.rivers.RiverNetwork;
import core.util.GridSpline;
import core.util.Hash;
import core.util.Noise;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Cliff coasts and beaches (the user, 2026-11-19: "what determines if a
 * beach is flat with sand or a chasm?"). Before, every coast was a low ramp:
 * within 16 blocks of the sea the land never rose more than about 20 blocks
 * (98 % of shores less than 10; CoastCliffs, scratch tool, seed 0), so high
 * ground met the sea only by chance and there were no stony shores.
 *
 * WHAT A CLIFF COAST IS. Cliffs are the seaward edge of land that is high
 * anyway: chalk downs, coastal plateaus, uplands like Cornwall or Brittany,
 * mountains meeting the sea. The land behind stays high, usually rising
 * further inland; big rivers have cut valleys down to the sea through it
 * (coves, rias), small streams hang above the sea and fall into it as
 * waterfalls. Where the high land ends along the coast, the cliffs get lower
 * and give way to beaches in bays and on low plains.
 *
 * WHICH COASTS. A coast character, 0 (beach) .. 1 (cliff), decided on the
 * coast nodes and carried to the nodes around (cliffField):
 *  - a regional noise about FIELD_NODES across, cut so that
 *    WorldSettings.cliffShare of the coastline is cliff (threshold: the
 *    score's measured distribution);
 *  - headlands lean to cliffs and bays to beaches (RegionLayout.coastNoise);
 *  - hard rock leans to cliffs (the uplift's hardness noise, seed + 23).
 *
 * HOW THE LAND GETS HIGH (raise, RegionGenerator step 4). After the erosion,
 * the land behind a cliff coast is raised as a whole, a plateau: the cliff
 * height (WorldSettings.cliffHeight, 0.65 .. 1.35 of it by noise) times a
 * regional weight, in full to PLATEAU_FULL nodes inland and fading out by
 * PLATEAU_END, so the land behind the cliff top stays high and then sinks
 * gently, never in a rim. Rivers keep their course: the bigger ones are not
 * raised and run in canyons through the plateau down to the sea (as rivers
 * do through uplifted land), the smaller ones rise with the land and fall
 * off the cliff. The drainage and the river network are worked out after
 * this, on the raised land. Along a coast the height follows the regional
 * weight, so cliffs sink gradually into the beach stretches. The sea floor
 * in front of a cliff is made deeper (seaFloor), so cliffs plunge instead of
 * standing on a shelf.
 * Rejected, round 21: (1) extra uplift in a band 2-5 nodes behind the shore,
 * before the erosion: it raised the coast's edge, but land further in
 * drained sideways to the river mouths and stayed low, a raised rim around
 * low land, "a pizza crust" (the user), with cliffs starting abruptly next
 * to beaches. (2) A raised base level for the erosion on cliff coasts (the
 * sea counted as cliff-height high): only the land draining straight to that
 * coast rose, and where a big river nearby drains the land behind, that
 * strip was 100 blocks wide (seed 0 at -3814 -3404: cliff top 106, land
 * behind back to 70): the same crust.
 *
 * THE FACE (block level; shape, from Region.smoothHeight and from the river
 * network's ground). The B-spline smooths the step between the high coast
 * nodes and the sea floor into a slope one or two nodes wide. Within a strip
 * behind the shore (0.8 .. 1.2 x STRIP_NODES nodes wide, by noise) the ground
 * is raised to the highest natural ground straight inland from the point (up
 * to the strip's edge): the land behind is extended out to the sea, where it
 * ends in a face a few blocks wide at the natural ground's own waterline,
 * sometimes with a little beach or rock at its foot (FOOT_MAX). A valley
 * stays open: straight inland from its floor everything is low. Only ever
 * raises the ground. The river network fits its levels to this same ground,
 * so a stream reaching the cliff top runs to the edge and falls into the sea
 * as one waterfall (RiverNetwork.PLUNGE_MIN); the user: rivers meeting the
 * cliffs "can work as a waterfall".
 *
 * Cliffs, the band on top of them and the water at their foot get vanilla's
 * stony shore biome (WorldModel.climate, info).
 *
 * Deltas, later: every river mouth is listed in mouths (position, direction,
 * half width, discharge); a delta would add land in a fan there.
 */
public final class Coast {
    // ---- the coast character (node grid) --------------------------------------
    /** Size of the regional cliff / beach patches (nodes): about 1800 blocks at xz scale 1. */
    static final double FIELD_NODES = 110;
    /**
     * Half width of the change from beach to cliff, in units of the score (the
     * regional noise spans about -0.66 .. 0.66): along a coast the cliffs get
     * lower over about 12 nodes before the beach.
     */
    static final double SOFT = 0.08;
    /** Weight of headlands (+) / bays (-) and of hard rock in the score. */
    static final double HEADLAND_W = 0.12, HARD_W = 0.04;
    /** coastNoise at which a headland (or bay) counts in full. */
    static final double HEADLAND_FULL = 0.15;
    /**
     * Mountains behind a coast lean it to cliff: MOUNTAIN_W added to the score
     * as the highest expected elevation (relief0, base blocks) straight inland
     * within MOUNTAIN_REACH nodes goes from MOUNTAIN_LOW to MOUNTAIN_HIGH. The
     * plateau behind such a cliff then runs up into the range, and the rivers
     * off the range cross it and fall into the sea.
     */
    static final double MOUNTAIN_W = 0.25, MOUNTAIN_LOW = 40, MOUNTAIN_HIGH = 110, MOUNTAIN_REACH = 30;
    /** The character is carried this far from the coast (nodes); everything that uses it lies closer. */
    static final double FIELD_REACH = 12;

    // ---- height (node grid, after the erosion: raise) ----------------------------
    /** The raise's extent: the regional noise from this far below the threshold (0) to SOFT above it (1). */
    static final double REGION_LOW = 0.2;
    /** The land is raised in full up to PLATEAU_FULL nodes from the sea, fading out by PLATEAU_END (under the distance cap, 64). */
    static final double PLATEAU_FULL = 22, PLATEAU_END = 60;
    /** The raise varies by +-RAISE_VARY of itself, and grows by up to RAISE_LIFT blocks in places (raise). */
    static final double RAISE_VARY = 0.25, RAISE_LIFT = 20;
    /** Up to COAST_NEAR_0 nodes from the sea (fading by COAST_NEAR_1) the raise follows the coast's character where that is lower. */
    static final double COAST_NEAR_0 = 4, COAST_NEAR_1 = 12;
    /*
     * Until 2026-11-20 rivers from 1 to 5 times a creek's discharge were raised
     * less and bigger ones not at all (RIVER_CUT_0/1), so big rivers ran in
     * canyons through the plateau; now every river rises with the land and
     * falls off the cliff (the user: "let rivers of any size become a
     * waterfall"). The no-dams pass keeps them flowing.
     */
    /** After the raise every node still stands this far (base blocks) above the node it drains to (raise: no dams). */
    static final double DRAIN_FALL = 0.15;
    /** The sea floor in front of a cliff is up to SEA_DEEPEN base blocks deeper, out to SEA_REACH nodes from the land. */
    static final double SEA_DEEPEN = 5.0, SEA_REACH = 2.5;

    // ---- the face (blocks) ----------------------------------------------------------
    /** Width of the raised strip behind the shore (nodes), times 0.8 .. 1.2 by noise: just past the B-spline's slope. */
    static final double STRIP_NODES = 1.25;
    /** Widest beach or rock at the foot of a cliff (nodes); most cliffs have none (squared noise). */
    static final double FOOT_MAX = 0.25;
    /**
     * Long beaches (longBeach): stretches about LONG_WAVE blocks long (the noise over LONG_FROM, about a
     * third of the coast) where the land is cut to a flat ramp LONG_MIN .. LONG_MAX blocks deep, from
     * LONG_LOW to LONG_TOP base blocks over the sea (under the beach biome's limit), then a bank of
     * LONG_BANK blocks per block up to the ground as it was.
     */
    static final double LONG_WAVE = 420, LONG_FROM = 0.1, LONG_MIN = 10, LONG_MAX = 35, LONG_LOW = 0.4, LONG_TOP = 1.4, LONG_BANK = 0.7, LONG_CUT = 10, LONG_SHORE_MAX = 4;
    /**
     * Gentlest slope (blocks per block) assumed when measuring the distance
     * from the waterline (locate). The face is placed from the natural ground's
     * own waterline, not from the node grid's coast (half way between the last
     * land and the first sea node): the two lie 3-10 blocks apart, which left a
     * beach that wide at the foot of every cliff.
     */
    static final double MIN_SHORE_SLOPE = 0.05;
    /** The cliff line wanders this far (nodes) about the node grid's coast, at about WOBBLE_WAVE nodes. */
    static final double WOBBLE = 0.12, WOBBLE_WAVE = 0.8;
    /**
     * Indentations (the user, 2026-11-21: make the stone cliff / ocean boundary
     * "less smooth, give it some notches and identations"): the face is moved
     * inland, and the land in front of it cut down to an inlet INDENT_FLOOR
     * deep (times y scale), by up to INDENT_SMALL blocks in notches about
     * INDENT_SMALL_WAVE blocks apart and INDENT_BIG in bays about
     * INDENT_BIG_WAVE apart (each on the peaks of its noise only, so most of
     * the coast keeps its line), plus INDENT_RAG either way, ragging the edge
     * (all times the xz scale and the cliff character). Sampled at the
     * waterline point straight seaward, so an indentation keeps its depth
     * across the face: its sides run inland, not along the coast. The
     * smooth wobble (WOBBLE, 2 blocks over 13) was all there was before.
     */
    static final double INDENT_SMALL = 5.0, INDENT_SMALL_WAVE = 11, INDENT_BIG = 10.0, INDENT_BIG_WAVE = 32, INDENT_RAG = 1.5;
    /** Inlet floor (blocks under sea level, times y scale), and the width (blocks) over which the cut eases in. */
    static final double INDENT_FLOOR = 3.0, INDENT_EASE = 1.5;
    /** Natural ground under INDENT_LOW (blocks above sea level) up to INDENT_SLIVER blocks seaward of the old face's foot is cut as well (shape). */
    static final double INDENT_LOW = 3.0, INDENT_SLIVER = 5.0;
    /** No cliff is more than this many times the cliff height above the slope it stands on (mountain coasts). */
    static final double CAP = 2.5;
    /** Where the distance field folds (between two coasts, on narrow land), the face fades out: gradient below these. */
    static final double MEDIAL_LO = 0.35, MEDIAL_HI = 0.75;
    static final double MIN_CLIFF = 0.02;
    /** Plate worlds: plunge basins keep this many nodes from a region border (the B-spline's reach and one more). */
    static final double EDGE_CLEAR = 3;
    /** Points straight inland at which the cliff top is looked for (top). */
    static final int TOP_SAMPLES = 4;

    // ---- the sea at the coast, and where falls land -------------------------------------
    /** Every sea node next to land lies at least this deep (blocks, times yScale) in the smooth ground (clearSea). */
    static final double SEA_CLEAR = 1.5;
    /** A stream reaching the sea at least this high (blocks) falls into a plunge basin (as RiverNetwork.PLUNGE_MIN). */
    static final double PLUNGE_MIN = 6;
    /**
     * Plunge basin (the user: "make sure where it splashes is deeper and wider
     * than usual"): a round bowl on the stream's line out to sea, its near rim
     * just past the stretch whose banks hold the land node's water level
     * (RiverNetwork.heldStretch: the waterfall stands at the rim), radius
     * 2 + BASIN_R_PER x the drop (at most a node; at least enough to reach
     * the sea node), floor 3 + BASIN_D_PER x the drop below sea level, at
     * most BASIN_D_MAX. Where the stretch leaves no room before
     * RiverNetwork.PLUNGE_END (wide rivers on short edges), no basin.
     * (First the bowl was centred 3/4 of the way to the sea node: on a 16
     * block edge it reached into the held stretch, pulled the land node's
     * level down to the sea, and the fall moved upstream as a cascade.)
     */
    static final double BASIN_R_PER = 0.35, BASIN_D_PER = 0.35, BASIN_D_MAX = 16;
    /**
     * Largest basin radius (nodes). A whole node (16 blocks at xz scale 1),
     * centred well past the sea node, swallowed the coast beside a 31-block
     * fall (seed 0 at -1281 2448); the splash itself is RiverRasterizer's pool.
     */
    static final double BASIN_R_MAX = 0.6;
    /**
     * Stairs (the user: walls that go "outwards", a waterfall "that falls
     * into part of the cliff as it flows down, following kinda of a stair
     * shape"): about half the falls of at least STAIR_MIN_DROP blocks, where
     * the edge has room, drop over 1 .. LEDGE_MAX rounded ledges between the
     * lip and the basin, each a disc of radius at least LEDGE_R_MIN (and wider
     * than the stream) at its own height, cut into the cliff and built out
     * over the water. The river network sees them, so the stream falls from
     * ledge to ledge. The other falls (and those with no room) are coves
     * ("inwards"): RiverRasterizer's plunge pool wraps round the lip.
     */
    static final double STAIR_MIN_DROP = 10, LEDGE_R_MIN = 3.0;
    static final int LEDGE_MAX = 3;
    /** The rims of ledges and basins bulge out and cut in by up to this share of their radius (RiverNetwork.wallNoise). */
    static final double WALL_WOBBLE = 0.22;
    /** Kinds of entries in basins. */
    private static final float BOWL = 0f, LEDGE = 1f;

    // ---- wave erosion: notches and sea stacks ---------------------------------------
    /**
     * Wave-cut notches (the user, 2026-11-20: stone cliffs "sometimes eroded
     * into (going 0-3 blocks deep like the waterfalls do, but to a lesser
     * extend"): at the foot of a stone cliff (one that gets the stony shore:
     * character x cliff top at least STONY_MIN) the rock is hollowed from sea
     * level up to NOTCH_H_MIN .. NOTCH_H_MAX blocks (times y scale, and times
     * the square root of its depth's share, so it rises and falls with the
     * depth along the coast: an arch), up to NOTCH_DEPTH blocks (times xz
     * scale) in from the face, its back rounded.
     * A regional noise keeps it to about half the cliff coast and varies the
     * depth from 0 to the full NOTCH_DEPTH. RiverRasterizer cuts it as a
     * grotto, with the grotto's roof, dryness and pillar rules (notch).
     */
    static final double NOTCH_DEPTH = 3.0, NOTCH_H_MIN = 3.0, NOTCH_H_MAX = 8.0;
    /*
     * On some stretches (about a fifth of the coast, a regional noise) notches
     * rise to 60-100 % of the cliff's height (notch; 2026-11-20 first a fixed
     * 16 blocks), under the grotto roof.
     */
    /**
     * A notch's floor lies 1 or 2 blocks under sea level (notchFloor), so the
     * sea runs in: the waves do the cutting (the user: "the damage always
     * start at sea level of 1-2 blocks below as water needs to be getting
     * inside the cliffs"). Since 2026-11-20 (first: floor at the sea's
     * surface, 2-5 blocks high).
     */
    public static int notchFloor(long seed, double wx, double wz) {
        return Noise.simplex(seed + 94, wx / 7.0, wz / 7.0) > 0 ? -2 : -1;
    }
    /**
     * Sea stacks (the user: "tall and eroded into stone cliff islands
     * disconnected from the edge of the continent ... a structure of stone that
     * has sustained wave erosion for longer than the surrounding terrain ...
     * 1 every 100 meters of varying sizes but usually tall and narrow"). One
     * candidate per square of STACK_SPACING blocks (times xz scale), kept with
     * STACK_CHANCE where it lies STACK_OFF_LO .. STACK_OFF_HI nodes off a stone
     * cliff coast (character at least STACK_MIN_CLIFF, cliff top behind it at
     * least STONY_MIN), in water no deeper than STACK_MAX_DEPTH (times y
     * scale), and at least STACK_GAP blocks of water from the coast. Radius
     * STACK_R_MIN .. STACK_R_MAX blocks (times xz scale, mostly the low end),
     * its outline wobbling by STACK_WOBBLE; height 90-105 % of the cliff top
     * behind it, its crown rounded off; with STACK_COMPANION a smaller stack
     * beside it (75-100 % of that height). Rock just under the water rings each (STACK_SKIRT blocks
     * wide). Notches undercut them too, at most a third of their radius deep.
     */
    // STACK_SPACING was 100 until 2026-11-20; 82 gives 1.5 x the candidate squares
    // (the user: "make them 50% more common but dont increase the likelyhood of
    // them having an arch": ARCH_CHANCE per stack stays).
    static final double STACK_SPACING = 82, STACK_CHANCE = 0.7, STACK_OFF_LO = 0.45, STACK_OFF_HI = 2.5, STACK_MAX_DEPTH = 16;
    static final double STACK_R_MIN = 2.0, STACK_R_MAX = 6.0, STACK_WOBBLE = 0.3, STACK_SKIRT = 2.5, STACK_COMPANION = 0.35;
    static final double STACK_MIN_CLIFF = 0.5, STACK_GAP = 4.0;
    static final int STACK_TRIES = 8;
    /**
     * Stack outlines are lobed, not round (the user: "make their top down
     * shape a bit less circular, with some more randomness"): the radius
     * varies round each stack by two to three waves of its own (up to
     * STACK_LOBES of it all told), then wobbles as before. STACK_R_GROW: the
     * largest a stack can grow over its radius.
     */
    static final double STACK_LOBES = 0.45, STACK_R_GROW = (1.0 + STACK_LOBES) * (1.0 + STACK_WOBBLE);
    /**
     * Sea arches (the user: "from time to time (50/50), make one that is
     * connected to the shore by an arch that lets you row a boat beneath or
     * that is connected by an arch to another stone stack ... waves have
     * eroded its bottom"): ARCH_CHANCE of the stacks get one, to a smaller
     * stack beside it (half of them; they get one if they have none) or to
     * the shore, straight inland, if the water is at most ARCH_SPAN_MAX
     * blocks across. A deck ARCH_HW_MIN .. ARCH_HW_MAX blocks wide each side
     * (times xz scale) at ARCH_DECK of the lower end's height, running
     * ARCH_INTO_CLIFF blocks into the cliff; under it an opening (a grotto
     * through the whole width) from ARCH_FLOOR blocks under the sea up to
     * ARCH_UNDER_SHARE of the deck (at least ARCH_UNDER_MIN, and 4 below the
     * deck), rounded down to the water at its ends.
     */
    static final double ARCH_CHANCE = 0.5, ARCH_SPAN_MAX = 28, ARCH_HW_MIN = 1.5, ARCH_HW_MAX = 3.0, ARCH_DECK_SPREAD = 0.15;
    /** Largest height difference (blocks, times y scale) between the two ends of an arch. */
    static final double ARCH_HEIGHT_GAP = 10;
    static final double ARCH_INTO_CLIFF = 4, ARCH_UNDER_SHARE = 0.55, ARCH_UNDER_MIN = 4, ARCH_FLOOR = 6;

    // ---- caves (guard) ---------------------------------------------------------------
    /**
     * Land within COAST_GUARD blocks (times xz scale) of the coast is kept
     * free of caves from its surface down to GUARD_DEPTH blocks under it, and
     * to at least GUARD_BELOW_SEA blocks under sea level: beaches, stony
     * shores and the faces of cliffs, which caves would open from the side.
     */
    static final double COAST_GUARD = 24;
    static final int GUARD_DEPTH = 10, GUARD_BELOW_SEA = 6, STACK_GUARD_BELOW = 16;

    // ---- the biome (WorldModel.climate) --------------------------------------------
    /** Cliffs at least this high (base blocks) get the stony shore biome ... */
    public static final double STONY_MIN = 8.0;
    /** ... on the face, this far (nodes) back on top of it, and this far out over the water at its foot. */
    public static final double STONY_TOP = 0.3, STONY_SEA = 0.3;
    /**
     * Since 2026-11-20 the stony shore also reaches up to STONY_INLAND_LO ..
     * STONY_INLAND_HI blocks inland from the coast and STONY_SEA_LO ..
     * STONY_SEA_HI blocks out to sea past the face's foot (times the xz
     * scale), by how much a regional noise says (stonyReach). Out at sea it
     * keeps the ocean's sand disks off the water in front of the cliff
     * (the user: "spread ... deeper into the ocean so sand patches dont spawn
     * in them"; the mod also keeps sand disks out of the biome, CreekDisks).
     */
    public static final double STONY_INLAND_LO = 40, STONY_INLAND_HI = 50, STONY_SEA_LO = 16, STONY_SEA_HI = 24;

    // ------------------------------------------------------------------------------------
    // Planning (RegionGenerator)
    // ------------------------------------------------------------------------------------

    /** Sorted samples of the score's noise, to turn cliffShare into a threshold. */
    private static final double[] SCORES;
    static {
        int m = 20000;
        double[] v = new double[m];
        for (int k = 0; k < m; k++) {
            long a = Hash.of(0x434C494646L, k), b = Hash.mix(a), c = Hash.mix(b);
            double x = Hash.unit(a) * 5000.0, z = Hash.unit(b) * 5000.0, y = Hash.unit(c) * 5000.0;
            double coast = 0.24 * Noise.fbm(11, x * 0.37, z * 0.37, 3) + 0.10 * Noise.fbm(12, y * 0.37, x * 0.37, 4);
            v[k] = score(Noise.simplex(13, x, z), coast, Noise.fbm(14, z * 0.53, y * 0.53, 2));
        }
        Arrays.sort(v);
        SCORES = v;
    }

    private static double score(double regional, double coastNoise, double hard) {
        return regional + HEADLAND_W * Noise.clamp(coastNoise / HEADLAND_FULL, -1, 1) + HARD_W * hard;
    }

    /** Score above which a place is cliff, so that `share` of all places are. */
    static double threshold(double share) {
        int i = (int) Math.round((1.0 - share) * (SCORES.length - 1));
        return SCORES[Math.max(0, Math.min(SCORES.length - 1, i))];
    }

    /**
     * Signed distance to the coast in nodes, for every node of an n x n grid:
     * on land (land[k]) the distance to the nearest sea node minus 0.5, at sea
     * minus (the distance to the nearest land node minus 0.5); 0 lies half way
     * between the last land and the first sea node. Two-pass chamfer (steps 1
     * and sqrt 2, within about 8 % of the true distance), capped at 64.
     */
    static float[] signedDistance(int n, boolean[] land) {
        float[] toSea = chamfer(n, land, false), toLand = chamfer(n, land, true);
        float[] d = new float[n * n];
        for (int k = 0; k < d.length; k++) d[k] = land[k] ? toSea[k] - 0.5f : -(toLand[k] - 0.5f);
        return d;
    }

    private static float[] chamfer(int n, boolean[] land, boolean target) {
        final float inf = 64f, d1 = 1f, d2 = (float) Math.sqrt(2.0);
        float[] d = new float[n * n];
        for (int k = 0; k < d.length; k++) d[k] = land[k] == target ? 0f : inf;
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int k = j * n + i;
                if (d[k] == 0f) continue;
                float b = d[k];
                if (i > 0) b = Math.min(b, d[k - 1] + d1);
                if (j > 0) {
                    b = Math.min(b, d[k - n] + d1);
                    if (i > 0) b = Math.min(b, d[k - n - 1] + d2);
                    if (i < n - 1) b = Math.min(b, d[k - n + 1] + d2);
                }
                d[k] = b;
            }
        }
        for (int j = n - 1; j >= 0; j--) {
            for (int i = n - 1; i >= 0; i--) {
                int k = j * n + i;
                if (d[k] == 0f) continue;
                float b = d[k];
                if (i < n - 1) b = Math.min(b, d[k + 1] + d1);
                if (j < n - 1) {
                    b = Math.min(b, d[k + n] + d1);
                    if (i < n - 1) b = Math.min(b, d[k + n + 1] + d2);
                    if (i > 0) b = Math.min(b, d[k + n - 1] + d2);
                }
                d[k] = Math.min(b, inf);
            }
        }
        return d;
    }

    /**
     * The coast character, 0 (beach) .. 1 (cliff), of every node within
     * FIELD_REACH nodes of a coast (0 elsewhere); dist from signedDistance.
     * It is decided ON the coast (the nodes either side of it) and every
     * other node takes the value of its nearest coast node, so a stretch of
     * coast has one character from the sea floor in front to the strip
     * behind. (Evaluated at every node, the hardness and coastline noises
     * changed it within a node or two inland.) Node (i, j) of region (rx, rz)
     * sits at global node coordinates (rx n + i + 0.5, rz n + j + 0.5), as in
     * RegionLayout.uplift.
     */
    static float[] cliffField(long seed, WorldSettings s, RegionLayout layout, int rx, int rz, int n, float[] dist, float[] relief0) {
        return cliffField(seed, s, layout, rx, rz, n, dist, relief0, 0, n);
    }

    /** As above on a grid of n nodes that starts off nodes before region (rx, rz) of size rn (plate worlds: RegionGenerator.erodeExtended). */
    static float[] cliffField(long seed, WorldSettings s, RegionLayout layout, int rx, int rz, int n, float[] dist, float[] relief0, int off, int rn) {
        int nn = n * n;
        float[] c = new float[nn];
        if (s.cliffShare <= 0 || s.cliffHeight <= 0) return c;
        double t = threshold(s.cliffShare);
        GridSpline.Nodes distNodes = (i, j) -> (i >= 0 && j >= 0 && i < n && j < n) ? dist[j * n + i] : -64.0;
        double[] g = new double[3];
        int[] src = new int[nn];
        float[] d = new float[nn];
        for (int k = 0; k < nn; k++) {
            boolean coast = Math.abs(dist[k]) < 0.51f;                     // last land and first sea nodes
            src[k] = coast ? k : -1;
            d[k] = coast ? 0f : Float.MAX_VALUE;
            if (!coast) continue;
            if (s.cliffShare >= 1) { c[k] = 1f; continue; }
            int i = k % n, j = k / n;
            double gx = (double) rx * rn - off + i + 0.5, gz = (double) rz * rn - off + j + 0.5;
            double sc = score(Noise.simplex(seed + 81, gx / FIELD_NODES, gz / FIELD_NODES),
                layout.coastNoise(i - off + 0.5, j - off + 0.5), Noise.fbm(seed + 23, gx / 7.0, gz / 7.0, 2));
            // Mountains behind the coast lean it to cliff (the user: plateaus
            // "more likely to connect to the central mountains", so rivers
            // gather there and fall off the cliff): the highest expected
            // elevation (relief0) straight inland within MOUNTAIN_REACH nodes,
            // from MOUNTAIN_LOW (nothing) to MOUNTAIN_HIGH (MOUNTAIN_W).
            GridSpline.sampleGrad(distNodes, i, j, g);
            double grad = Math.hypot(g[1], g[2]), high = 0;
            if (grad > 1e-6) {
                for (double q = 2; q <= MOUNTAIN_REACH; q += 2) {
                    int qi = (int) Math.round(i + g[1] / grad * q), qj = (int) Math.round(j + g[2] / grad * q);
                    if (qi < 0 || qj < 0 || qi >= n || qj >= n) break;
                    high = Math.max(high, relief0[qj * n + qi]);
                }
            }
            sc += MOUNTAIN_W * smoothstep(MOUNTAIN_LOW, MOUNTAIN_HIGH, high);
            c[k] = (float) smoothstep(t - SOFT, t + SOFT, sc);
        }
        nearestSource(n, d, src);
        for (int k = 0; k < nn; k++) {
            if (src[k] >= 0 && src[k] != k && Math.abs(dist[k]) <= FIELD_REACH) c[k] = c[src[k]];
        }
        return c;
    }

    /** Two-pass chamfer that carries the index of the nearest source node (d: 0 at sources, MAX_VALUE elsewhere). */
    private static void nearestSource(int n, float[] d, int[] src) {
        final float d1 = 1f, d2 = (float) Math.sqrt(2.0);
        float[] cost = {d1, d1, d2, d2};
        for (int pass = 0; pass < 2; pass++) {
            boolean fwd = pass == 0;
            int s = fwd ? -1 : 1;
            for (int jj = 0; jj < n; jj++) {
                int j = fwd ? jj : n - 1 - jj;
                for (int ii = 0; ii < n; ii++) {
                    int i = fwd ? ii : n - 1 - ii, k = j * n + i;
                    // Neighbours already visited in this pass: behind on the row, and the row before.
                    int[] ni = {i + s, i, i + s, i - s}, nj = {j, j + s, j + s, j + s};
                    for (int q = 0; q < 4; q++) {
                        if (ni[q] < 0 || nj[q] < 0 || ni[q] >= n || nj[q] >= n) continue;
                        int m = nj[q] * n + ni[q];
                        if (src[m] < 0) continue;
                        float v = d[m] + cost[q];
                        if (v < d[k]) {
                            d[k] = v;
                            src[k] = src[m];
                        }
                    }
                }
            }
        }
    }

    /** Cliff height of the coast at global node coordinates (gx, gz), base blocks: 0.65 .. 1.35 of the setting. */
    static double cliffHeight(long seed, WorldSettings s, double gx, double gz) {
        double q = Noise.clamp(0.5 + 0.75 * Noise.simplex(seed + 84, gx / 45.0, gz / 45.0), 0, 1);
        return s.cliffHeight * (0.65 + 0.7 * q);
    }

    /**
     * How much every land node is raised (base blocks; RegionGenerator step
     * 4, after the erosion): the land behind cliff coasts, a plateau. Its
     * extent is the regional noise (wider than the coast's own character,
     * from REGION_LOW below the threshold), at full height to PLATEAU_FULL
     * nodes from the sea and fading out by PLATEAU_END, so it never ends in
     * a rim. Near the coast (to COAST_NEAR_1 nodes) it follows the coast's
     * character where that is lower, so in a bay the land climbs from the
     * beach to the plateau behind. Rivers (from RIVER_CUT_0 to RIVER_CUT_1
     * times a creek's discharge, by the erosion's drainage) are raised less,
     * the bigger ones not at all: they keep their course and level and run
     * in a canyon through the plateau to the sea; smaller streams rise with
     * the land and fall off the cliff. cont and dist as in step 1, cliff
     * from cliffField, drain the drainage the erosion left on h (base
     * blocks).
     *
     * NO DAMS. Where the raise fades inland, a stream flowing towards the
     * coast would have to climb it; where the stream itself falls more
     * gently than that, it was dammed into a pond (seed 0, 3 x 3 regions:
     * lakes on rivers 381 -> 664, of the same total size). So, going
     * upstream along the erosion's drainage, the raise may only shrink as
     * fast as the ground itself rises: every node stays at least DRAIN_FALL
     * above the node it drains to, and there are no new pits. On flat land
     * the plateau reaches further up the valleys, as aggradation behind an
     * uplift does.
     */
    static float[] raise(long seed, WorldSettings s, int rx, int rz, int n, float[] cont, float[] dist, float[] cliff,
                         FlowField drain, float[] h, float[] relief0) {
        return raise(seed, s, rx, rz, n, cont, dist, cliff, drain, h, relief0, 0, n, null);
    }

    /** As above on a grid of n nodes that starts off nodes before region (rx, rz) of size rn; pw: the plate world (null otherwise; then the raise is carried inland globally, platesRaise). */
    static float[] raise(long seed, WorldSettings s, int rx, int rz, int n, float[] cont, float[] dist, float[] cliff,
                         FlowField drain, float[] h, float[] relief0, int off, int rn, PlateWorld pw) {
        long gx0 = (long) rx * rn - off, gz0 = (long) rz * rn - off;
        float[] o = new float[n * n];
        if (s.cliffShare <= 0 || s.cliffHeight <= 0) return o;
        double t = threshold(s.cliffShare);
        float[] near = maxFilter(n, relief0, (int) MOUNTAIN_REACH);          // mountains nearby widen the plateau's region too
        boolean any = false;
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int k = j * n + i;
                if (cont[k] <= 0) continue;
                double d = dist[k] + 0.5;                                    // nodes to the nearest sea node
                if (d >= PLATEAU_END) continue;
                double gx = (double) gx0 + i + 0.5, gz = (double) gz0 + j + 0.5;
                o[k] = (float) baseRaise(seed, s, t, gx, gz, d, cliff[k], near[k]);
                // Plate worlds: whole basins of the continent's drainage are kept or skipped (PlateWorld.macroKeep).
                if (pw != null && s.fewerPlateaus && o[k] > 0 && !pw.macroKeep(gx, gz)) o[k] = 0;
                any |= o[k] > 0;
            }
        }
        if (pw != null) return platesRaise(seed, gx0, gz0, n, cont, drain, h, o, pw);
        if (!any) return o;
        for (int c : drain.order) {                                         // receivers before donors
            int r = drain.receiver[c];
            if (r < 0 || drain.isOcean(r)) continue;
            // DRAIN_FALL was 0.01 until 2026-11-20: on flat land the pass raised all
            // of it to the level of the node it drained to, a dead-flat terrace
            // 300 blocks wide (seed 0 at 137 -1500, its lakes discs). Now each node
            // stands 0.5-1.5 x DRAIN_FALL over its receiver: the top climbs gently
            // and unevenly inland.
            double jitter = 0.5 + Hash.unit(Hash.of(seed ^ 0x44524E46L, gx0 + c % n, gz0 + c / n));
            float need = (float) (o[r] - (h[c] - h[r]) + DRAIN_FALL * jitter);
            if (o[c] < need) o[c] = need;
        }
        if (s.fewerPlateaus) skipBasins(seed, gx0, gz0, n, drain, o);
        return o;
    }

    /**
     * The raise at (gx, gz) before it is carried up the rivers (base blocks):
     * d nodes from the sea, cliff the cliff field there (NaN: none known, the
     * macro grid), near the highest expected elevation within MOUNTAIN_REACH.
     */
    static double baseRaise(long seed, WorldSettings s, double t, double gx, double gz, double d, double cliff, double near) {
        if (d >= PLATEAU_END) return 0;
        double reg = smoothstep(t - REGION_LOW, t + SOFT, Noise.simplex(seed + 81, gx / FIELD_NODES, gz / FIELD_NODES)
            + MOUNTAIN_W * smoothstep(MOUNTAIN_LOW, MOUNTAIN_HIGH, near));
        if (reg <= 0) return 0;
        double w = Double.isNaN(cliff) ? 0 : 1.0 - smoothstep(COAST_NEAR_0, COAST_NEAR_1, d);
        double ch = w * Math.min(Double.isNaN(cliff) ? reg : cliff, reg) + (1.0 - w) * reg;
        double fade = 1.0 - smoothstep(PLATEAU_FULL, PLATEAU_END, d);
        // Not one even lift: flat lowland lifted evenly stayed dead flat (seed
        // 0 at 137 -1500: 26 blocks over 300 blocks, and every lake on it a
        // disc). +-RAISE_VARY by a noise ~12 nodes across, plus up to
        // RAISE_LIFT (times y scale) where a broader noise is high (the user:
        // "raise them 0-20 blocks higher at places").
        double vary = 1.0 + RAISE_VARY * Noise.fbm(seed + 87, gx / 12.0, gz / 12.0, 3);
        double lift = RAISE_LIFT * s.yScale * smoothstep(0.0, 0.5, Noise.fbm(seed + 88, gx / 35.0, gz / 35.0, 2));
        return (cliffHeight(seed, s, gx, gz) * vary + lift) * ch * fade;
    }

    /**
     * Plate worlds: the raise carried inland. Region grids are bounded, and
     * the raise is carried up a river basin from where it meets the sea: a
     * basin whose mouth lay outside one region's grid was raised by the grid
     * that saw the mouth and not by the other, and where the two were
     * cross-faded a plateau stopped in a straight line along the border (the
     * user, 2026-12-04, seed -1946282371437530460 between regions 6,-6 and
     * 6,-7: "tall plateaus too suddenly stop along the line"; there the two
     * grids differed by 32 blocks over all their overlap). Now it is carried
     * up the continent's global drainage (PlateWorld.macroRaise, kept or
     * skipped by whole macro basins), the same for every region, and here
     * only the grid's own streams are kept from climbing into it, by at most
     * LOCAL_CAP more (a higher dam is left to make a lake).
     */
    private static float[] platesRaise(long seed, long gx0, long gz0, int n, float[] cont, FlowField drain, float[] h, float[] o, PlateWorld pw) {
        float[] base = new float[n * n];
        for (int k = 0; k < n * n; k++) {
            if (cont[k] <= 0) { o[k] = 0; continue; }
            double m = pw.macroRaiseAt(gx0 + k % n + 0.5, gz0 + k / n + 0.5);
            if (m > o[k]) o[k] = (float) m;
            base[k] = o[k];
        }
        for (int c : drain.order) {                                         // receivers before donors
            int r = drain.receiver[c];
            if (r < 0 || drain.isOcean(r) || cont[c] <= 0 || o[r] <= 0) continue;
            double jitter = 0.5 + Hash.unit(Hash.of(seed ^ 0x44524E46L, gx0 + c % n, gz0 + c / n));
            float need = (float) Math.min(o[r] - (h[c] - h[r]) + DRAIN_FALL * jitter, base[c] + LOCAL_CAP);
            if (o[c] < need) o[c] = need;
        }
        return o;
    }

    /** platesRaise: the most a region's own streams raise the ground over the global raise, base blocks. */
    static final double LOCAL_CAP = 6;

    /**
     * Fewer plateaus (WorldSettings.fewerPlateaus; the user, 2026-11-28: "I
     * dont want plateaus to be placed then lowered ... just dont place them at
     * all half the time"). Measured (PlateauDiag): 95 % of the land the map
     * calls plateau is this raise (without it, plateaus are 3 % of land, not
     * 22 %); it lifts 46 % of all land by 4+ blocks, more inland than by the
     * sea, because the no-dams pass above carries it up every river basin that
     * drains out through a raised coast.
     *
     * So whole river basins go without it: each basin (the land that drains
     * to one river mouth, by the erosion's drainage) is kept or skipped by a
     * noise SKIP_NODES across at its mouth, so neighbouring mouths along a
     * coast mostly choose alike and a cliff coast does not flicker raised /
     * not raised. Skipped after the no-dams pass, whole basins at once: water
     * never flows from one basin into another, so no stream meets a raise it
     * would have to climb. Where a kept basin meets a skipped one the land
     * steps at their divide (a ridge), the plateau's edge.
     *
     * How many basins: skipping half of them (noise under 0) cut the plateaus
     * only 22 -> 18 % of land (4 seeds, 3 x 3 regions each): the raised land
     * left stands higher over its unraised neighbours, so more of it counts as
     * plateau. Skipping where the noise is under SKIP_BELOW (most basins, about
     * 85 %) halves what one sees: 22 -> 11 %.
     * Rejected (the same day): lowering half the flat high land after the
     * shaping (RegionGenerator.lowerPlateaus): ranges fell steeply into the
     * lowered plains ("steep, ugly and unnatural"). Also tried, too weak:
     * skipping the raise in half the area before the no-dams pass (the pass
     * carried it back up the skipped valleys: 22 -> 19 %), and narrowing the
     * raise's area (21 -> 17.6 %).
     */
    static final double SKIP_NODES = 110, SKIP_BELOW = 0.4;

    private static void skipBasins(long seed, long gx0, long gz0, int n, FlowField drain, float[] o) {
        int[] mouth = new int[n * n];
        java.util.Arrays.fill(mouth, -1);
        for (int c : drain.order) {                                         // receivers before donors
            int r = drain.receiver[c];
            mouth[c] = r < 0 || drain.isOcean(r) || mouth[r] < 0 ? c : mouth[r];
        }
        for (int k = 0; k < n * n; k++) {
            if (o[k] <= 0 || mouth[k] < 0) continue;
            int q = mouth[k];
            double gx = (double) gx0 + q % n + 0.5, gz = (double) gz0 + q / n + 0.5;
            if (Noise.simplex(seed + 89, gx / SKIP_NODES, gz / SKIP_NODES) < SKIP_BELOW) o[k] = 0;
        }
    }
    /** The largest value of a within r nodes (a square) of every node: a max filter along rows, then columns. */
    private static float[] maxFilter(int n, float[] a, int r) {
        float[] row = new float[n * n], out = new float[n * n];
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
            float m = -Float.MAX_VALUE;
            for (int q = Math.max(0, i - r); q <= Math.min(n - 1, i + r); q++) m = Math.max(m, a[j * n + q]);
            row[j * n + i] = m;
        }
        for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
            float m = -Float.MAX_VALUE;
            for (int q = Math.max(0, j - r); q <= Math.min(n - 1, j + r); q++) m = Math.max(m, row[q * n + i]);
            out[j * n + i] = m;
        }
        return out;
    }

    /** Sea floor of a sea node (base blocks) in front of a cliff: deeper near the land. */
    static double seaFloor(double h, double cliff, double dist) {
        if (cliff <= 0) return h;
        double w = cliff * (1.0 - smoothstep(1.0, SEA_REACH + 0.5, 0.5 - dist));   // 0.5 - dist = nodes to the nearest land node
        return w <= 0 ? h : Math.min(h, -(2.5 + SEA_DEEPEN * w));
    }

    /**
     * Makes every sea node next to land really sea (RegionGenerator, after
     * the lake basins): the smooth ground at its centre (the B-spline there
     * weighs the node 16/36, its 4 sides 4/36 each, its corners 1/36) must
     * lie at least SEA_CLEAR (x yScale) below sea level; where high land
     * around a narrow inlet lifts it above that, the node is lowered.
     * Otherwise a river ending at that node ends in land: seed 0 at -2392
     * -1224, a waterfall off the plateau fell into a pool cut off from the
     * sea by a 5-block strip of beach (the user). Lowering a node only lowers
     * its neighbours' values, so one pass settles all. The border band (cont
     * <= -0.5) keeps its exact shared heights.
     */
    static void clearSea(long seed, WorldSettings s, int rx, int rz, int n, float[] cont, float[] h, Halo halo) {
        double clear = SEA_CLEAR * s.yScale;
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int k = j * n + i;
                if (h[k] >= 0 || cont[k] <= -0.5f) continue;
                boolean nearLand = false;
                double sum = 0;
                for (int dj = -1; dj <= 1; dj++) {
                    for (int di = -1; di <= 1; di++) {
                        int ii = i + di, jj = j + dj;
                        double v = (ii >= 0 && jj >= 0 && ii < n && jj < n) ? h[jj * n + ii]
                            : Halo.virtual(halo, seed, s, rx, rz, n, ii, jj);
                        if (v >= 0) nearLand = true;
                        sum += (di == 0 ? 4 : 1) * (dj == 0 ? 4 : 1) * v;
                    }
                }
                double at = sum / 36.0;
                if (nearLand && at > -clear) h[k] -= (float) ((at + clear) * 36.0 / 16.0);
            }
        }
    }

    /**
     * The coast as the blocks and the river network see it (RegionGenerator,
     * after the lake basins, before the river network): h are the final node
     * heights (sea below 0, as the flow routing has it; the array is shared
     * with the Region), field the character from cliffField, flow the final
     * routing with its discharge (for the plunge basins).
     */
    static Coast build(long seed, WorldSettings s, int rx, int rz, int n, float[] h, float[] field, FlowField flow, Halo halo) {
        return build(seed, s, rx, rz, n, h, field, flow, halo, 0, null, null);
    }

    /** Plate worlds: the ground at global node (gi, gj) past a region's border (PlateWorld.edgeHeight), final blocks. */
    interface Outside { double at(long gi, long gj); }

    /**
     * As above, the coast seen on the region's grid extended by off nodes past
     * its border on every side (plate worlds): fieldE the character on that
     * grid ((n + 2 off)^2, RegionGenerator.erodeExtended's), outside the ground
     * past the border. Both regions at a border then see the same coast there,
     * and the cliff faces run on across it. (Until 2026-12-05 every region saw
     * open sea past its border, so its faces were faded out over the last 4 to
     * 10 nodes, and cliff coasts died at every border: within 4 nodes of one
     * 2-3 % of the coast was cliff, 24 % elsewhere; the user: "cliff coasts are
     * dying near region borders".) Internally every grid is the extended one:
     * node-space (u, v) of the region is (u + off, v + off) there.
     */
    static Coast build(long seed, WorldSettings s, int rx, int rz, int n, float[] h, float[] field, FlowField flow, Halo halo,
                       int off, float[] fieldE, Outside outside) {
        int nn = n * n, N = n + 2 * off, NN = N * N;
        double cell = s.cellSize();
        float[] hE = h, fE = field;
        if (off > 0) {
            hE = new float[NN];
            for (int J = 0; J < N; J++) for (int I = 0; I < N; I++) {
                int i = I - off, j = J - off;
                hE[J * N + I] = i >= 0 && j >= 0 && i < n && j < n ? h[j * n + i] : (float) outside.at((long) rx * n + i, (long) rz * n + j);
            }
            fE = fieldE;
        }
        boolean[] land = new boolean[NN];
        for (int k = 0; k < NN; k++) land[k] = hE[k] >= 0;
        float[] dist = signedDistance(N, land);
        // Nodes whose B-spline support (2 nodes each way) may hold a cliff face.
        byte[] seedNear = new byte[NN], near = new byte[NN];
        double inland = STRIP_NODES * 1.2 + 1.5, seaward = FOOT_MAX + STONY_SEA + WOBBLE + 1.5;
        for (int k = 0; k < NN; k++) {
            if (fE[k] > MIN_CLIFF && dist[k] < inland && dist[k] > -seaward) seedNear[k] = 1;
        }
        dilate(N, seedNear, near, 2);

        final float[] fh = hE;
        GridSpline.Nodes natural = off == 0
            ? (i, j) -> (i >= 0 && j >= 0 && i < n && j < n) ? h[j * n + i] : Halo.virtual(halo, seed, s, rx, rz, n, i, j)
            : (i, j) -> (i >= 0 && j >= 0 && i < N && j < N) ? fh[j * N + i] : outside.at((long) rx * n + i - off, (long) rz * n + j - off);
        GridSpline.Nodes naturalR = off == 0 ? natural : (i, j) -> natural.get(i + off, j + off);   // in the region's node space

        // Plunge basins where a stream reaches the sea high up. The network is
        // not built yet; the final routing says where streams meet the sea,
        // the width law how wide they are (RiverNetwork.computeWidths).
        double creek = Math.max(s.rivers.minCatchmentCells, RiverNetwork.CREEK_START * s.rivers.minCatchmentBlocks2 / (cell * cell));
        double widthQ = Math.max(s.rivers.minCatchmentCells, s.rivers.minCatchmentBlocks2 / (cell * cell));
        List<float[]> basins = new ArrayList<>();
        byte[] basinSeed = new byte[NN], basinNear = new byte[NN];
        for (int a = 0; a < nn; a++) {
            int b = flow.receiver[a];
            if (h[a] < 0 || b < 0 || !flow.isOcean(b) || flow.discharge[a] < creek || h[a] < PLUNGE_MIN) continue;
            double ax = (a % n + 0.5) * cell, az = (a / n + 0.5) * cell, bx = (b % n + 0.5) * cell, bz = (b / n + 0.5) * cell;
            double len = Math.hypot(bx - ax, bz - az), drop = h[a], ux = (bx - ax) / len, uz = (bz - az) / len;
            double hw = 0.5 * s.rivers.widthCoeff * Math.pow(Math.max(1.0, flow.discharge[a] / widthQ), s.rivers.widthExp);
            double rim = RiverNetwork.heldStretch(hw, len) + 1.0;                 // along the line from A
            double end = RiverNetwork.PLUNGE_END * len;                           // the last place a fall may stand
            if (rim > end - 1.0) continue;
            // Stairs: rounded ledges between the rim and the basin (see
            // STAIR_MIN_DROP). The last one stands where the cliff meets the sea
            // along the stream's line, so half of it is built out over the water
            // and the stream drops off its outer edge; earlier ones step down to
            // it. (First the ledges started at the rim: the last one sat behind
            // the cliff edge and the stream ran between high walls on it, a
            // gorge, not a ledge; seed 0 at -1281 2448.)
            int from = basins.size();                                             // this stream's ledges and bowl start here
            double at = rim;                                                      // where the next part begins
            if (drop >= STAIR_MIN_DROP && (Hash.of(seed ^ 0x5354414952L, a) & 3L) < 2) {
                double lr = Math.max(LEDGE_R_MIN, hw + 3.0), grow = 1.0 + WALL_WOBBLE;
                double cross = len;                                               // the natural waterline along the line
                for (double t = rim; t < len + cell; t += 0.5) {
                    if (GridSpline.sample(naturalR, (ax + t * ux) / cell - 0.5, (az + t * uz) / cell - 0.5) < 0) { cross = t; break; }
                }
                // Ledge centres: never into the held stretch, and the last one's
                // outer edge (where the stream drops into the basin) before `end`.
                double first = rim + grow * lr, last = Math.min(Math.max(cross, first), end + 1.0 - 0.6 * lr);
                int ledges = last < first ? 0 : (int) Math.min(LEDGE_MAX, 1 + Math.floor((last - first) / (1.6 * lr)));
                for (int q = 0; q < ledges; q++) {
                    double c = ledges == 1 ? last : first + (last - first) * q / (ledges - 1.0);
                    double share = 1.0 - (q + 1.0) / (ledges + 1.0);
                    double level = Math.max(2.0, drop * share * (0.85 + 0.3 * Hash.unit(Hash.of(seed ^ 0x4C454447L, a, q))));
                    basins.add(new float[] {(float) (ax + c * ux), (float) (az + c * uz), (float) lr, (float) level, LEDGE});
                    at = c + 0.6 * lr;                                             // the next part takes the ledge's outer edge
                }
            }
            double r = Math.max((len - at) / 2.0 + 1.0, Math.min(2.0 + BASIN_R_PER * drop, BASIN_R_MAX * cell));
            double c = at + (1.0 + WALL_WOBBLE) * r;                              // the bowl's centre (may lie past B): its rim, even grown, past `at`
            double depth = Math.min(BASIN_D_MAX, 3.0 + BASIN_D_PER * drop);
            basins.add(new float[] {(float) (ax + c * ux), (float) (az + c * uz), (float) r, (float) depth, BOWL});
            // Plate worlds: the neighbour region does not cut this stream's basins,
            // so none within EDGE_CLEAR nodes of the border (both sides then agree).
            if (halo != null) {
                double lo = EDGE_CLEAR * cell, hi = n * cell - lo;
                boolean atEdge = false;
                for (int q = from; q < basins.size(); q++) {
                    float[] bq = basins.get(q);
                    double rr = bq[2] * (1.0 + WALL_WOBBLE);
                    if (bq[0] - rr < lo || bq[1] - rr < lo || bq[0] + rr > hi || bq[1] + rr > hi) atEdge = true;
                }
                if (atEdge) { basins.subList(from, basins.size()).clear(); continue; }
            }
            basinSeed[(a / n + off) * N + a % n + off] = 1;
            basinSeed[(b / n + off) * N + b % n + off] = 1;
            int ci = (int) Math.round((ax + c * ux) / cell - 0.5), cj = (int) Math.round((az + c * uz) / cell - 0.5);
            if (ci >= 0 && cj >= 0 && ci < n && cj < n) basinSeed[(cj + off) * N + ci + off] = 1;      // the node the bowl's centre lies in
        }
        dilate(N, basinSeed, basinNear, 2);
        for (float[] bq : basins) { bq[0] += (float) (off * cell); bq[1] += (float) (off * cell); }   // to the extended grid's blocks

        double originX = Region.originOfX(rx, s) - off * cell, originZ = Region.originOfZ(rz, s) - off * cell;
        List<float[]> stacks = new ArrayList<>(), arches = new ArrayList<>();
        seaStacks(seed, s, N, originX, originZ, dist, fE, natural, stacks, arches);
        byte[] stackNear = new byte[NN];
        for (float[] st : stacks) {
            int reach = (int) Math.ceil((st[2] * STACK_R_GROW + STACK_SKIRT + 1.0) / cell) + 1;
            int ci = (int) Math.floor(st[0] / cell), cj = (int) Math.floor(st[1] / cell);
            for (int dj = -reach; dj <= reach; dj++) for (int di = -reach; di <= reach; di++) {
                int ii = ci + di, jj = cj + dj;
                if (ii >= 0 && jj >= 0 && ii < N && jj < N) stackNear[jj * N + ii] = 1;
            }
        }
        for (float[] ar : arches) {                                   // along each arch, a node either side
            double len = Math.hypot(ar[2] - ar[0], ar[3] - ar[1]);
            for (double t = 0; t <= len; t += cell * 0.5) {
                double x = ar[0] + (ar[2] - ar[0]) * t / Math.max(len, 1e-6), z = ar[1] + (ar[3] - ar[1]) * t / Math.max(len, 1e-6);
                int ci = (int) Math.floor(x / cell), cj = (int) Math.floor(z / cell);
                for (int dj = -1; dj <= 1; dj++) for (int di = -1; di <= 1; di++) {
                    int ii = ci + di, jj = cj + dj;
                    if (ii >= 0 && jj >= 0 && ii < N && jj < N) stackNear[jj * N + ii] = 1;
                }
            }
        }

        return new Coast(seed, s, N, off, originX, originZ, fE, dist, near, natural, List.of(),
            basins.toArray(new float[0][]), basinNear, stacks.toArray(new float[0][]), stackNear, arches.toArray(new float[0][]));
    }

    /**
     * Deck height of an arch between ends of heights a and b: on average the
     * lower end's height, 85-115 % of it, never above the higher end (the
     * user: "should not be always at 80% height, make it on average at 100%").
     */
    private static double archDeck(long h, double a, double b) {
        double lo = Math.min(a, b), hi = Math.max(a, b);
        return Math.min(hi, lo * (1.0 - ARCH_DECK_SPREAD + 2.0 * ARCH_DECK_SPREAD * Hash.unit(Hash.mix(h ^ 0x4445434BL))));
    }

    /**
     * The sea stacks of a region (see STACK_SPACING) into out: {x, z
     * (grid-local blocks), radius, height (blocks above sea level), shape
     * seed}; and their arches (see ARCH_CHANCE) into arches: {x0, z0, x1, z1
     * (the deck's ends, grid-local blocks), half width, deck height, height
     * of the opening, span start, span end (shares of the deck's length where
     * the opening begins and ends)}. Candidates come from squares in world
     * coordinates and are kept only where their centre lies in this region,
     * so the choice does not depend on the region grid.
     */
    private static void seaStacks(long seed, WorldSettings s, int n, double originX, double originZ,
                                  float[] dist, float[] field, GridSpline.Nodes natural, List<float[]> out, List<float[]> arches) {
        double cell = s.cellSize(), spacing = STACK_SPACING * s.xzScale, size = n * cell, ys = s.yScale;
        GridSpline.Nodes distNodes = (i, j) -> (i >= 0 && j >= 0 && i < n && j < n) ? dist[j * n + i] : -64.0;
        long gx0 = (long) Math.floor(originX / spacing), gz0 = (long) Math.floor(originZ / spacing);
        long gx1 = (long) Math.floor((originX + size) / spacing), gz1 = (long) Math.floor((originZ + size) / spacing);
        double[] g = new double[3];
        for (long gz = gz0; gz <= gz1; gz++) {
            for (long gx = gx0; gx <= gx1; gx++) {
                long hsh = Hash.of(seed ^ 0x5354434BL, gx, gz);
                if (Hash.unit(hsh) >= STACK_CHANCE) continue;
                // Up to STACK_TRIES points in the square; the first that fits is
                // kept. (One point per square: the strip just off a cliff coast
                // is narrow, and seed 0 got one stack per 460 blocks of cliff.)
                long h1 = 0, h2 = 0, h3 = 0, h4 = 0, h5 = 0;
                double px = 0, pz = 0, u = 0, v = 0, off = 0, nx = 0, nz = 0, top = 0, r = 0;
                boolean found = false;
                for (int t = 0; t < STACK_TRIES && !found; t++) {
                    h1 = Hash.mix(hsh + 7919L * t); h2 = Hash.mix(h1); h3 = Hash.mix(h2); h4 = Hash.mix(h3); h5 = Hash.mix(h4);
                    px = (gx + 0.1 + 0.8 * Hash.unit(h1)) * spacing - originX;
                    pz = (gz + 0.1 + 0.8 * Hash.unit(h2)) * spacing - originZ;
                    if (px < 0 || pz < 0 || px >= size || pz >= size) continue;           // another region's
                    u = px / cell - 0.5;
                    v = pz / cell - 0.5;
                    GridSpline.sampleGrad(distNodes, u, v, g);
                    off = -g[0];
                    double grad = Math.hypot(g[1], g[2]);
                    if (off < STACK_OFF_LO || off > STACK_OFF_HI || grad < 1e-6) continue;   // not just off a coast
                    int i = (int) Math.round(u), j = (int) Math.round(v);
                    if (i < 0 || j < 0 || i >= n || j >= n || field[j * n + i] < STACK_MIN_CLIFF) continue;   // not a cliff coast
                    if (GridSpline.sample(natural, u, v) < -STACK_MAX_DEPTH * ys) continue;   // too deep
                    // The cliff top behind it: the highest ground from just past the
                    // coast to 1.5 nodes inland (along the distance field's gradient).
                    nx = g[1] / grad;
                    nz = g[2] / grad;
                    top = -Double.MAX_VALUE;
                    for (double q = off + 0.5; q <= off + 1.5; q += 0.5) top = Math.max(top, GridSpline.sample(natural, u + nx * q, v + nz * q));
                    if (top < STONY_MIN * ys) continue;                                // not a stone cliff
                    r = (STACK_R_MIN + (STACK_R_MAX - STACK_R_MIN) * Math.pow(Hash.unit(h3), 2)) * s.xzScale;
                    if (off * cell - r * STACK_R_GROW < STACK_GAP * s.xzScale) continue;   // would touch the cliff
                    found = true;
                }
                if (!found) continue;
                // About as tall as the land it broke away from (the user: "they
                // should be about the size as the terrain they separated from";
                // first 55-100 % of the cliff top).
                double height = top * (0.9 + 0.15 * Hash.unit(h4));
                out.add(new float[] {(float) px, (float) pz, (float) r, (float) height, (float) (Hash.mix(h4) & 0xFFFFF)});
                float[] mate = null;
                long hA = Hash.mix(h5 ^ 0x41524348L), hB = Hash.mix(hA), hW = Hash.mix(hB);
                boolean arch = Hash.unit(hA) < ARCH_CHANCE;
                // An arched stack wants a mate half the time: it gets a companion.
                if (Hash.unit(h5) < STACK_COMPANION || (arch && Hash.unit(hB) < 0.5)) {
                    // A smaller one beside it, on the seaward side or along the coast.
                    long h6 = Hash.mix(h5), h7 = Hash.mix(h6), h8 = Hash.mix(h7);
                    double a = Math.atan2(-nz, -nx) + (Hash.unit(h6) - 0.5) * Math.PI;          // half circle facing the sea
                    double r2 = Math.max(1.5 * s.xzScale, r * (0.5 + 0.3 * Hash.unit(h7)));
                    // Water between them: 3-9 blocks; for an arch's mate 4-12 (the
                    // user: "let them spread even 10 meters apart").
                    double d = r + r2 + (arch ? 4.0 + 8.0 * Hash.unit(h8) : 3.0 + 6.0 * Hash.unit(h8)) * s.xzScale;
                    double qx = px + Math.cos(a) * d, qz = pz + Math.sin(a) * d;
                    double qoff = -GridSpline.sample(distNodes, qx / cell - 0.5, qz / cell - 0.5);
                    if (qx >= 0 && qz >= 0 && qx < size && qz < size && qoff * cell - r2 * STACK_R_GROW >= STACK_GAP * s.xzScale) {
                        mate = new float[] {(float) qx, (float) qz, (float) r2, (float) (height * (0.75 + 0.25 * Hash.unit(h7))), (float) (Hash.mix(h8) & 0xFFFFF)};
                        out.add(mate);
                    }
                }
                if (!arch) continue;
                // The arch (ARCH_CHANCE): to the mate if there is one and the coin
                // says so (or the shore is too far), else to the shore straight
                // inland. Its deck runs from one centre to the other (into the
                // cliff, for the shore); the opening spans the water between.
                double hw = (ARCH_HW_MIN + (ARCH_HW_MAX - ARCH_HW_MIN) * Hash.unit(hW)) * s.xzScale;
                double shoreX = px + nx * off * cell, shoreZ = pz + nz * off * cell;
                double toShore = off * cell - r;
                boolean toMate = mate != null && (Hash.unit(hB) < 0.5 || toShore > ARCH_SPAN_MAX * s.xzScale);
                double x1, z1, deck, open0, open1;
                // Never an arch between ends of very different height (the user:
                // stacks "should not connect to something with a huge y difference
                // to them (>10 blocks)"): to the mate only if within ARCH_HEIGHT_GAP,
                // to the shore only if the cliff top is.
                boolean mateOk = mate != null && Math.abs(mate[3] - height) <= ARCH_HEIGHT_GAP * s.yScale;
                boolean shoreOk = Math.abs(top - height) <= ARCH_HEIGHT_GAP * s.yScale;
                if (toMate && !mateOk) toMate = false;
                if (!toMate && !shoreOk) {
                    if (!mateOk) continue;
                    toMate = true;
                }
                if (toMate) {
                    x1 = mate[0];
                    z1 = mate[1];
                    double len = Math.hypot(x1 - px, z1 - pz);
                    deck = archDeck(hW, height, mate[3]);
                    open0 = r / len;
                    open1 = 1.0 - mate[2] / len;
                } else {
                    if (toShore > ARCH_SPAN_MAX * s.xzScale) continue;           // too far to bridge
                    x1 = shoreX + nx * ARCH_INTO_CLIFF * s.xzScale;
                    z1 = shoreZ + nz * ARCH_INTO_CLIFF * s.xzScale;
                    double len = Math.hypot(x1 - px, z1 - pz);
                    deck = archDeck(hW, height, top);
                    open0 = r / len;
                    open1 = (off * cell) / len;
                }
                double under = Math.min(deck - 4.0 * s.yScale, Math.max(ARCH_UNDER_MIN * s.yScale, ARCH_UNDER_SHARE * deck));
                if (under < ARCH_UNDER_MIN * s.yScale || open1 - open0 <= 0) continue;   // too low for a boat
                arches.add(new float[] {(float) px, (float) pz, (float) x1, (float) z1, (float) hw, (float) deck, (float) under,
                    (float) open0, (float) open1});
            }
        }
    }

    /** out[k] = 1 for every node within `by` nodes (Chebyshev) of a node with in[k] = 1. */
    private static void dilate(int n, byte[] in, byte[] out, int by) {
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                if (in[j * n + i] == 0) continue;
                for (int dj = -by; dj <= by; dj++) for (int di = -by; di <= by; di++) {
                    int ii = i + di, jj = j + dj;
                    if (ii >= 0 && jj >= 0 && ii < n && jj < n) out[jj * n + ii] = 1;
                }
            }
        }
    }

    /** The same coast with the river mouths of the final network listed (for deltas). */
    Coast withMouths(RiverNetwork net, int apron) {
        List<Mouth> list = new ArrayList<>();
        FlowField f = net.flow;
        int w = net.w;
        for (int a = 0; a < w * net.h; a++) {
            if (!net.hasEdge(a)) continue;
            int b = f.receiver[a];
            if (b >= 0 && !f.isOcean(b)) continue;
            int ai = a % w - apron, aj = a / w - apron;
            if (ai < 0 || aj < 0 || ai >= n - 2 * off || aj >= n - 2 * off) continue;    // the apron belongs to the neighbour
            double ax = (ai + off + 0.5) * cell, az = (aj + off + 0.5) * cell, bx = ax, bz = az;
            if (b >= 0) {
                bx = (b % w - apron + off + 0.5) * cell;
                bz = (b / w - apron + off + 0.5) * cell;
            }
            double len = Math.hypot(bx - ax, bz - az);
            list.add(new Mouth(originX + 0.5 * (ax + bx), originZ + 0.5 * (az + bz), net.halfWidth[a], f.discharge[a],
                len > 0 ? (bx - ax) / len : 0, len > 0 ? (bz - az) / len : 0));
        }
        return new Coast(seed, settings, n, off, originX, originZ, cliffG, distG, near, natural, list, basins, basinNear, stacks, stackNear, arches);
    }

    /**
     * Fills p.coastGuardY (WorldModel.chunk): land columns within COAST_GUARD
     * blocks (times xz scale) of the coast are kept free of caves from their
     * surface down to GUARD_DEPTH under it and GUARD_BELOW_SEA under sea
     * level (the mod's Shield). The coast is the node grid's (dist), within a
     * few blocks of the waterline, so the reach has room to spare.
     */
    public void guard(core.rivers.ColumnPatch p) {
        int seaTop = settings.seaLevel - 1, floor = settings.minY + 1;
        double reach = COAST_GUARD * settings.xzScale;
        double cu = (p.x0 + 0.5 * p.w - originX) / cell - 0.5, cv = (p.z0 + 0.5 * p.h - originZ) / cell - 0.5;
        if (GridSpline.sample(distNodes, cu, cv) * cell > reach + 1.5 * cell) return;        // far inland: nothing to do
        for (int i = 0; i < p.w * p.h; i++) {
            int g = p.groundY[i];
            if (g < seaTop) continue;                                       // under the sea: not a beach
            double u = (p.x0 + i % p.w + 0.5 - originX) / cell - 0.5, v = (p.z0 + i / p.w + 0.5 - originZ) / cell - 0.5;
            if (GridSpline.sample(distNodes, u, v) * cell > reach) continue;
            // Sea stacks and arches (onStack) are guarded down to STACK_GUARD_BELOW
            // under the sea and flagged (the mod gives them stone, no sand). The
            // guard covers everything from coastGuardY up except a grotto's own
            // hollow (Shield.protects); until 2026-11-20 it began above the
            // hollow, which left a notched stack's foot open to caves (the user:
            // "dont let caves breach stone pillars").
            boolean stack = onStackG(u, v);
            if (stack) p.flags[i] |= core.rivers.ColumnPatch.STACK;
            int y = Math.max(floor, Math.min(g - GUARD_DEPTH, seaTop - (stack ? STACK_GUARD_BELOW : GUARD_BELOW_SEA)));
            p.coastGuardY[i] = (short) Math.min(y, g);
        }
    }

    // ------------------------------------------------------------------------------------
    // The coast of one region, as the blocks see it
    // ------------------------------------------------------------------------------------

    /**
     * A river mouth (world coordinates): where the river reaches the sea, the
     * direction it flows out, its half width and discharge (nodes of rain).
     */
    public record Mouth(double x, double z, double halfWidth, double discharge, double dirX, double dirZ) {}

    private final long seed;
    private final WorldSettings settings;
    /** Size of the grid (the region's, extended by off nodes on every side in plate worlds). */
    private final int n;
    /** Plate worlds: nodes past the region's border the grid reaches (see build); 0 elsewhere. */
    private final int off;
    /** cliff and dist on the whole grid. */
    private final float[] cliffG, distG;
    private final double cell, originX, originZ, faceW, capRaise;
    /** Coast character per node of the region, 0 (beach) .. 1 (cliff). */
    public final float[] cliff;
    /** Signed distance to the coast per node (nodes, > 0 on land). */
    public final float[] dist;
    private final byte[] near;
    /** The node heights (the plain B-spline's nodes, with the region's virtual border nodes). */
    private final GridSpline.Nodes natural;
    private final GridSpline.Nodes distNodes;
    /** River mouths of the region (for deltas); empty until withMouths. */
    public final List<Mouth> mouths;
    /** Plunge basins {x, z (grid-local blocks), radius, depth below sea level}, and the nodes near them. */
    private final float[][] basins;
    private final byte[] basinNear;
    /** Sea stacks {x, z (grid-local blocks), radius, height above sea level}, and the nodes near them. */
    private final float[][] stacks;
    private final byte[] stackNear;
    /** Sea arches (see seaStacks for the layout). */
    private final float[][] arches;

    private Coast(long seed, WorldSettings s, int n, int off, double originX, double originZ, float[] cliff, float[] dist, byte[] near,
                  GridSpline.Nodes natural, List<Mouth> mouths, float[][] basins, byte[] basinNear, float[][] stacks, byte[] stackNear,
                  float[][] arches) {
        this.basins = basins;
        this.basinNear = basinNear;
        this.stacks = stacks;
        this.stackNear = stackNear;
        this.arches = arches;
        this.seed = seed;
        this.settings = s;
        this.n = n;
        this.off = off;
        this.cell = s.cellSize();
        this.originX = originX;
        this.originZ = originZ;
        this.faceW = 1.5 + 0.75 * s.xzScale;
        this.capRaise = CAP * s.cliffHeight * s.yScale;
        this.cliffG = cliff;
        this.distG = dist;
        this.cliff = inner(cliff, n, off);
        this.dist = inner(dist, n, off);
        this.near = near;
        this.natural = natural;
        this.mouths = List.copyOf(mouths);
        // Outside the grid: open sea (the region border is always deep sea).
        this.distNodes = (i, j) -> (i >= 0 && j >= 0 && i < n && j < n) ? dist[j * n + i] : -64.0;
    }

    /** The region's part of grid a (size n, off nodes past the region on every side). */
    private static float[] inner(float[] a, int n, int off) {
        if (off == 0) return a;
        int m = n - 2 * off;
        float[] o = new float[m * m];
        for (int j = 0; j < m; j++) System.arraycopy(a, (j + off) * n + off, o, j * m, m);
        return o;
    }

    /** The cliff line wanders about the node grid's coast (blocks). */
    private double wobble(double wx, double wz) {
        double w = WOBBLE_WAVE * cell;
        return WOBBLE * cell * Noise.fbm(seed + 82, wx / w, wz / w, 2);
    }

    /**
     * How far the face is moved inland at waterline point (wx, wz) (blocks;
     * negative: a block or so out), see INDENT_SMALL.
     */
    private double indent(double wx, double wz) {
        double xz = settings.xzScale;
        double small = Noise.smoothstep(0.1, 0.5, Noise.simplex(seed + 97, wx / (INDENT_SMALL_WAVE * xz), wz / (INDENT_SMALL_WAVE * xz)));
        double big = Noise.smoothstep(0.15, 0.55, Noise.simplex(seed + 98, wx / (INDENT_BIG_WAVE * xz), wz / (INDENT_BIG_WAVE * xz)));
        double rag = Noise.fbm(seed + 99, wx / (5 * xz), wz / (5 * xz), 2);
        return xz * (INDENT_SMALL * small + INDENT_BIG * big + INDENT_RAG * rag);
    }

    /** Width of the raised strip behind the shore here (blocks). */
    private double strip(double wx, double wz) {
        double q = Noise.clamp(0.5 + 0.75 * Noise.simplex(seed + 85, wx / (30 * cell), wz / (30 * cell)), 0, 1);
        return STRIP_NODES * (0.8 + 0.4 * q) * cell;
    }

    /** Beach or rock at the foot of the cliff here (blocks from the waterline to the top of the face): mostly none. */
    private double foot(double wx, double wz) {
        double q = Noise.clamp(0.5 + 0.75 * Noise.simplex(seed + 86, wx / (6 * cell), wz / (6 * cell)), 0, 1);
        return FOOT_MAX * cell * q * q;
    }

    /**
     * Where a point lies relative to the cliff: out[0] character, out[1]
     * distance from the coast (blocks, > 0 inland; the strip is measured
     * from it), out[2] strip width, out[3] foot width, out[4], out[5] the
     * inland direction (node space, unit length), out[6] distance from the
     * natural ground's waterline (blocks, > 0 inland; the face is placed
     * from it), less out[7], the indentation there (indent: so the face,
     * the wave-cut notches and the stony shore all follow it). False where
     * there is no cliff.
     */
    private boolean locate(double u, double v, double[] out) {
        return locate(u, v, out, -1);
    }

    /** As locate(u, v, out), but reaching `inland` blocks from the coast where that is beyond the strip (the biome). */
    private boolean locate(double u, double v, double[] out, double inland) {
        int i = (int) Math.floor(u + 0.5), j = (int) Math.floor(v + 0.5);
        if (i < 0 || j < 0 || i >= n || j >= n || near[j * n + i] == 0) return false;
        double c = bilinear(cliffG, u, v);
        if (c < MIN_CLIFF) return false;
        double[] g = new double[3];
        GridSpline.sampleGrad(distNodes, u, v, g);
        double grad = Math.hypot(g[1], g[2]);
        c *= smoothstep(MEDIAL_LO, MEDIAL_HI, grad);
        if (c < MIN_CLIFF) return false;
        double wx = originX + (u + 0.5) * cell, wz = originZ + (v + 0.5) * cell;
        double wob = wobble(wx, wz), d = g[0] * cell + wob, strip = strip(wx, wz);
        if (d >= Math.max(strip, inland)) return false;
        double nx = g[1] / grad, nz = g[2] / grad;
        // Distance from the waterline: height over the slope inland (first order).
        double[] hg = new double[3];
        GridSpline.sampleGrad(natural, u, v, hg);
        double slope = Math.max(MIN_SHORE_SLOPE, (hg[1] * nx + hg[2] * nz) / cell);
        out[0] = c;
        out[1] = d;
        out[2] = strip;
        out[3] = foot(wx, wz);
        out[4] = nx;
        out[5] = nz;
        double d6 = Noise.clamp(hg[0] / slope, -2 * cell, 2 * cell) + wob;
        // At the coast point straight seaward, by the smooth coast distance d
        // (not d6: on flat ground near the waterline that estimate jumps by
        // blocks between neighbours, the point sampled jumped with it, and
        // the indentation left pits behind the face and islets before it).
        out[7] = c * indent(wx - nx * d, wz - nz * d);
        out[6] = d6 - out[7];
        return true;
    }

    private double bilinear(float[] a, double u, double v) {
        int i = (int) Math.floor(u), j = (int) Math.floor(v);
        double fx = u - i, fz = v - j;
        return (at(a, i, j) * (1 - fx) + at(a, i + 1, j) * fx) * (1 - fz) + (at(a, i, j + 1) * (1 - fx) + at(a, i + 1, j + 1) * fx) * fz;
    }

    private float at(float[] a, int i, int j) {
        return (i >= 0 && j >= 0 && i < n && j < n) ? a[j * n + i] : 0f;
    }

    /**
     * Height of the cliff top at a located point: the highest natural ground
     * straight inland from it, up to the strip's inland edge (TOP_SAMPLES
     * points). A valley stays open: straight inland from its floor all is low.
     */
    private double top(double u, double v, double[] o) {
        double back = (o[2] - o[1]) / cell, best = -Double.MAX_VALUE;
        if (back <= 0) back = 0.5;                                     // past the strip (the biome only): just inland
        for (int k = 1; k <= TOP_SAMPLES; k++) {
            double t = back * k / TOP_SAMPLES;
            best = Math.max(best, GridSpline.sample(natural, u + o[4] * t, v + o[5] * t));
        }
        return best;
    }

    /** The natural ground at node-space (u, v): the plain B-spline (blocks relative to sea level). */
    double naturalAt(double u, double v) {
        return naturalG(u + off, v + off);
    }

    /** naturalAt in the grid's node space. */
    private double naturalG(double u, double v) {
        double s = GridSpline.sample(natural, u, v);
        return volcanoes == null ? s : s + volcanoes.residual(u - off, v - off, s);
    }

    /** Plate worlds: the region's volcanoes, whose part finer than the nodes naturalAt adds (null: none). */
    Volcanoes.Field volcanoes;

    /** The ground at node-space (u, v) with the cliff faces: what Region.smoothHeight and the river network use. */
    double ground(double u, double v) {
        u += off;
        v += off;
        return shapeG(u, v, naturalG(u, v));
    }

    /** The ground at node-space (u, v) with the cliff and the plunge basins, given the natural ground s there. */
    double shape(double u, double v, double s) {
        return shapeG(u + off, v + off, s);
    }

    private double shapeG(double u, double v, double s) {
        double g = s;
        double[] o = new double[8];
        if (locate(u, v, o)) {
            double face = smoothstep(o[3] - faceW, o[3], o[6]);
            if (face > 0) {
                double raise = Math.min(top(u, v, o) - s, capRaise);
                if (raise > 0) g = s + o[0] * face * raise;
            }
            // An indentation: the land between the face's foot, moved inland,
            // and where it stood is cut down to the inlet's floor (only there:
            // the sea further out keeps its floor).
            // Low ground (under INDENT_LOW) a little further out, up to
            // INDENT_SLIVER blocks past where the face's foot stood, goes too:
            // the natural ground's flat at the old waterline stood as a 1-block
            // bar across the mouth of each inlet (seed 2 at -2455 935).
            if (o[7] > 0) {
                double foot0 = o[3] - faceW, floor = -INDENT_FLOOR * settings.yScale, old = o[6] + o[7] - foot0;
                double bound = smoothstep(-INDENT_EASE, 0, old);
                if (s < INDENT_LOW) bound = Math.max(bound, smoothstep(-INDENT_EASE - INDENT_SLIVER, -INDENT_SLIVER, old));
                double cut = o[0] * smoothstep(0, 1, o[7]) * smoothstep(0, INDENT_EASE, foot0 - o[6]) * bound;
                if (cut > 0 && g > floor) g += (floor - g) * cut;
            }
        }
        if (g > 0) g = longBeach(u, v, g);
        if (basins.length > 0) g = falls(u, v, g);
        return stacks.length == 0 ? g : stacks(u, v, g);
    }

    /**
     * Land ground g at grid node-space (u, v) on a long beach: a flat ramp of sand from the water, however
     * steep the land behind it, which stands over it as a bank (the user, 2026-12-20: "make longer beaches at
     * certain places ... it would be cool if beaches were sometimes allowed to extend in a flatter way even if
     * the terrain they are connected to is steep"; until then a beach was as wide as the ground took to rise
     * two blocks). Only cuts land down, never under LONG_LOW, so the waterline stays where it was. Not on cliff
     * coasts.
     */
    private double longBeach(double u, double v, double g) {
        double ys = settings.yScale, xz = settings.xzScale, low = LONG_LOW * ys;
        if (g <= low) return g;
        double d = GridSpline.sample(distNodes, u, v) * cell;
        double far = LONG_MAX * xz + 2 * LONG_CUT * ys / LONG_BANK;          // (the highest bank: see below)
        if (d > far || d < -2 * cell) return g;          // past any bank (the steepest it could be); off the grid (reads as sea)
        double wx = originX + (u + 0.5) * cell, wz = originZ + (v + 0.5) * cell;
        double q = smoothstep(LONG_FROM, LONG_FROM + 0.3, Noise.simplex(seed + 131, wx / (LONG_WAVE * xz), wz / (LONG_WAVE * xz)));
        q *= 1 - smoothstep(MIN_CLIFF, 0.5, bilinear(cliffG, u, v));
        if (q <= 0) return g;
        double width = q * xz * (LONG_MIN + (LONG_MAX - LONG_MIN) * Noise.clamp(0.5 + 0.7 * Noise.simplex(seed + 132, wx / (90 * xz), wz / (90 * xz)), 0, 1));
        double top = LONG_TOP * ys, dd = Math.max(0, d);
        double ramp = dd <= width ? low + (top - low) * dd / Math.max(1, width) : top + (dd - width) * LONG_BANK;
        if (g <= ramp) return g;
        // Decided for the whole way in from the shore, from two points straight seaward and inland on it: the ground at
        // the waterline must be at the sea's (not a lake's shore high up), and the bank behind the sand (the ground where
        // the sand ends) at most LONG_CUT high, none from twice that (a cliff coast stays one). Fading the cut by its own
        // depth at each point instead brought it back in a ring inland round high water, a trench (the user, 2026-12-20,
        // seed 7936820910620887566 at -11906 6180: "this lake has a weird trench dug around it").
        double[] dg = new double[3];
        GridSpline.sampleGrad(distNodes, u, v, dg);
        double gl = Math.hypot(dg[1], dg[2]);
        if (gl < 1e-9) return g;
        double nx = dg[1] / gl, nz = dg[2] / gl, toShore = d / cell, toBack = (width - d) / cell;
        if (naturalG(u - nx * toShore, v - nz * toShore) > LONG_SHORE_MAX * ys) return g;   // (the node grid's coast lies a few blocks off the waterline)
        double back = naturalG(u + nx * toBack, v + nz * toBack) - top, max = LONG_CUT * ys;
        double w = 1 - smoothstep(max, 2 * max, back);
        return w <= 0 ? g : g - w * (g - ramp);
    }

    /** True if node-space (u, v) is near a sea stack (stackNear). */
    private boolean nearStack(double u, double v) {
        int i = (int) Math.floor(u + 0.5), j = (int) Math.floor(v + 0.5);
        return stacks.length > 0 && i >= 0 && j >= 0 && i < n && j < n && stackNear[j * n + i] != 0;
    }

    /**
     * The ground g at node-space (u, v) with the sea stacks: inside a stack's
     * wobbling outline its height, the crown rounded off over its outer
     * third and roughened by a couple of blocks; out to STACK_SKIRT past it,
     * rock a block or two under the water.
     */
    private double stacks(double u, double v, double g) {
        if (!nearStack(u, v)) return g;
        double lx = (u + 0.5) * cell, lz = (v + 0.5) * cell, wx = originX + lx, wz = originZ + lz;
        for (float[] st : stacks) {
            double d = Math.hypot(lx - st[0], lz - st[1]);
            if (d >= st[2] * STACK_R_GROW + STACK_SKIRT * settings.xzScale) continue;
            double rr = stackRadius(st, lx, lz, wx, wz);
            if (d >= rr + STACK_SKIRT * settings.xzScale) continue;
            if (d < rr) {
                double q = d / rr, rough = 1.0 + RiverNetwork.wallNoise(seed ^ 0x43524F57L, wx, wz);
                g = Math.max(g, st[3] - 0.35 * st[3] * Math.max(0.0, q - 0.66) * 3.0 * q - 1.5 * rough * settings.yScale);
            } else {
                g = Math.max(g, -1.2 - 1.5 * (d - rr) / settings.xzScale);
            }
        }
        for (float[] ar : arches) {
            double[] at = archAt(ar, lx, lz, wx, wz);
            if (at == null) continue;
            double rough = 1.0 + RiverNetwork.wallNoise(seed ^ 0x44454B4BL, wx, wz);
            g = Math.max(g, ar[5] - 0.75 * rough * settings.yScale);              // the deck
        }
        return g;
    }

    /**
     * The radius of stack st towards (lx, lz) (grid-local; wx, wz the same
     * in world blocks): its radius times its own lobes (two to three waves
     * round it, from its shape seed) and the wall wobble.
     */
    private double stackRadius(float[] st, double lx, double lz, double wx, double wz) {
        long h = Hash.of(seed ^ 0x4C4F4245L, (long) st[4]);
        long h1 = Hash.mix(h), h2 = Hash.mix(h1), h3 = Hash.mix(h2), h4 = Hash.mix(h3), h5 = Hash.mix(h4);
        double th = Math.atan2(lz - st[1], lx - st[0]);
        double lobes = 0.22 * Hash.unit(h) * Math.cos(2 * th + 2 * Math.PI * Hash.unit(h1))
                     + 0.15 * Hash.unit(h2) * Math.cos(3 * th + 2 * Math.PI * Hash.unit(h3))
                     + 0.08 * Hash.unit(h4) * Math.cos(5 * th + 2 * Math.PI * Hash.unit(h5));
        return st[2] * (1.0 + lobes) * (1.0 + STACK_WOBBLE * RiverNetwork.wallNoise(seed ^ 0x53544B57L, wx, wz));
    }

    /**
     * Where (lx, lz) lies on arch ar: {share of the deck's length from its
     * first end, 0..1}, or null if off its deck (half width, wobbling).
     */
    private double[] archAt(float[] ar, double lx, double lz, double wx, double wz) {
        double dx = ar[2] - ar[0], dz = ar[3] - ar[1], len2 = dx * dx + dz * dz;
        if (len2 < 1e-6) return null;
        double t = ((lx - ar[0]) * dx + (lz - ar[1]) * dz) / len2;
        if (t < 0 || t > 1) return null;
        double side = Math.abs((lz - ar[1]) * dx - (lx - ar[0]) * dz) / Math.sqrt(len2);
        double hw = ar[4] * (1.0 + 0.35 * RiverNetwork.wallNoise(seed ^ 0x41524357L, wx, wz));
        return side < hw ? new double[] {t} : null;
    }

    /** Height (blocks above sea level) of arch ar's opening at share t of its deck: rounded down to the water at its ends. */
    private static double archOpening(float[] ar, double t) {
        double s = (t - ar[7]) / (ar[8] - ar[7]);
        if (s <= 0 || s >= 1) return 0;
        return ar[6] * Math.pow(1.0 - (2 * s - 1) * (2 * s - 1), 0.35);
    }

    /** The level of the lowest hollow block of a notch or an arch's opening at node-space (u, v) (TerrainSource.notchFloor). */
    public int notchFloor(double u, double v) {
        return notchFloorG(u + off, v + off);
    }

    private int notchFloorG(double u, double v) {
        double lx = (u + 0.5) * cell, lz = (v + 0.5) * cell, wx = originX + lx, wz = originZ + lz;
        if (nearStack(u, v)) {
            for (float[] ar : arches) {
                double[] at = archAt(ar, lx, lz, wx, wz);
                if (at == null || archOpening(ar, at[0]) <= 0) continue;
                // Under an arch the water runs deep: from just above the sea floor,
                // ARCH_FLOOR blocks down at most.
                double floor = Math.floor(GridSpline.sample(natural, u, v)) + 1;
                return (int) Math.min(-1, Math.max(-ARCH_FLOOR * settings.yScale, floor));
            }
        }
        return notchFloor(seed, wx, wz);
    }

    /** The sea arches, for diagnostics: {x0, z0, x1, z1 (world blocks), half width, deck height, opening height} each. */
    public double[][] seaArches() {
        double[][] out = new double[arches.length][];
        for (int k = 0; k < arches.length; k++) {
            float[] a = arches[k];
            out[k] = new double[] {originX + a[0], originZ + a[1], originX + a[2], originZ + a[3], a[4], a[5], a[6]};
        }
        return out;
    }

    /** The sea stacks, for diagnostics: {x, z (world blocks), radius, height above sea level} each. */
    public double[][] seaStacks() {
        double[][] out = new double[stacks.length][];
        for (int k = 0; k < stacks.length; k++) out[k] = new double[] {originX + stacks[k][0], originZ + stacks[k][1], stacks[k][2], stacks[k][3]};
        return out;
    }

    /** True if node-space (u, v) is on a sea stack or its skirt (the biome: stony shore). */
    public boolean onStack(double u, double v) {
        return onStackG(u + off, v + off);
    }

    private boolean onStackG(double u, double v) {
        if (!nearStack(u, v)) return false;
        double lx = (u + 0.5) * cell, lz = (v + 0.5) * cell, wx = originX + lx, wz = originZ + lz;
        for (float[] st : stacks) {
            double d = Math.hypot(lx - st[0], lz - st[1]);
            if (d < st[2] * STACK_R_GROW + STACK_SKIRT * settings.xzScale
                && d < stackRadius(st, lx, lz, wx, wz) + STACK_SKIRT * settings.xzScale) return true;
        }
        for (float[] ar : arches) if (archAt(ar, lx, lz, wx, wz) != null) return true;
        return false;
    }

    /**
     * Wave-cut notch at node-space (u, v): the height (blocks above sea level)
     * up to which the rock is hollowed here, 0 for none (see NOTCH_DEPTH).
     * At the foot of a stone cliff, measured in from the face (where it is
     * half way up: the lower half stands in the water), and round the foot of
     * every sea stack, at most a third of its radius deep.
     */
    public double notch(double u, double v) {
        return notchG(u + off, v + off);
    }

    private double notchG(double u, double v) {
        double wx = originX + (u + 0.5) * cell, wz = originZ + (v + 0.5) * cell;
        double ys = settings.yScale, xz = settings.xzScale;
        double height = (NOTCH_H_MIN + (NOTCH_H_MAX - NOTCH_H_MIN) * Noise.clamp(0.5 + 0.7 * Noise.simplex(seed + 93, wx / 9.0, wz / 9.0), 0, 1)) * ys;
        // Some stretches reach NOTCH_H_TALL (the user: "up to 16 blocks high
        // sometimes (if the cliffs are 16 blocks tall)"); the rasterizer keeps
        // the grotto roof (3 blocks) above it, so only tall cliffs get it all.
        // ... and since 2026-11-20 as high as the cliff itself at most (the user:
        // "should actually reach as high as the cliffs are (in the max scenario,
        // keep it random)"): on those stretches 60-100 % of the cliff's (or the
        // stack's) height, by a finer noise; the roof still stays.
        double tall = Noise.smoothstep(0.25, 0.55, Noise.simplex(seed + 95, wx / (4 * cell), wz / (4 * cell)));
        double tallShare = 0.6 + 0.4 * Noise.clamp(0.5 + 0.8 * Noise.simplex(seed + 96, wx / 12.0, wz / 12.0), 0, 1);
        double fine = Noise.clamp(0.5 + 0.8 * Noise.fbm(seed + 92, wx / 10.0, wz / 10.0, 2), 0, 1);
        double best = 0;
        double mask = Noise.smoothstep(0.0, 0.3, Noise.simplex(seed + 91, wx / (5 * cell), wz / (5 * cell)));
        double[] o = new double[8];
        double cliffTop;
        if (mask > 0 && locate(u, v, o) && (cliffTop = top(u, v, o)) * o[0] >= STONY_MIN * ys) {
            double h = height + (Math.max(height, cliffTop * tallShare) - height) * tall;
            double share = mask * fine, depth = NOTCH_DEPTH * xz * share;
            double into = o[6] - (o[3] - 0.5 * faceW);
            if (depth >= 0.5 && into > -0.5 * faceW && into < depth) {
                // Tall where it is deep and coming down where it shallows along
                // the coast, so each opening is an arch (the user: "make the
                // damage go higher but slow down (to make an arch)"); its back
                // rounded (a quarter ellipse in from the face).
                double q = Math.max(0.0, into) / depth;
                best = h * Math.sqrt(share) * Math.sqrt(1.0 - q * q);
            }
        }
        if (nearStack(u, v)) {
            double lx = (u + 0.5) * cell, lz = (v + 0.5) * cell;
            for (float[] st : stacks) {
                double d = Math.hypot(lx - st[0], lz - st[1]);
                if (d >= st[2] * STACK_R_GROW) continue;
                double rr = stackRadius(st, lx, lz, wx, wz), into = rr - d;
                double depth = Math.min(NOTCH_DEPTH * xz * (0.4 + 0.6 * fine), rr / 3.0);   // the core stands
                if (into <= 0 || depth < 0.5 || into >= depth) continue;
                double q = into / depth, h = height + (Math.max(height, st[3] * tallShare) - height) * tall;
                best = Math.max(best, h * Math.sqrt(1.0 - q * q));
            }
            // Arches: the opening runs through the deck's whole width.
            for (float[] ar : arches) {
                double[] at = archAt(ar, lx, lz, wx, wz);
                if (at != null) best = Math.max(best, archOpening(ar, at[0]));
            }
        }
        return best;
    }

    /**
     * The ground g at node-space (u, v) with the ledges and plunge basins of
     * the falls into the sea. A ledge is a disc at its own height: inside it
     * the ground is that height, cut out of the cliff and built out over the
     * water (later, lower ledges of the same fall replace it, so they step
     * down). A basin is a round bowl below sea level, sqrt-shaped so its sides
     * are steep and its bottom wide; where it cuts into the cliff, the cliff
     * stands round it as a cove. Both rims bulge and cut in by WALL_WOBBLE.
     */
    private double falls(double u, double v, double g) {
        int i = (int) Math.floor(u + 0.5), j = (int) Math.floor(v + 0.5);
        if (i < 0 || j < 0 || i >= n || j >= n || basinNear[j * n + i] == 0) return g;
        double lx = (u + 0.5) * cell, lz = (v + 0.5) * cell;
        double grow = 1.0 + WALL_WOBBLE * RiverNetwork.wallNoise(seed, originX + lx, originZ + lz);
        for (float[] b : basins) {
            double r = b[2] * grow, dx = lx - b[0], dz = lz - b[1];
            if (Math.abs(dx) >= r || Math.abs(dz) >= r) continue;
            double q = (dx * dx + dz * dz) / (r * r);
            if (q >= 1) continue;
            g = b[4] == LEDGE ? b[3] : Math.min(g, -b[3] * Math.sqrt(1.0 - q));
        }
        return g;
    }

    /**
     * For the biome (WorldModel.climate): out[0] cliff character, out[1]
     * distance from the waterline (blocks, > 0 inland), out[2] where the face
     * reaches its top (blocks from the waterline; its foot is out[3] = the
     * face width further out), out[4] the height of the cliff top (blocks
     * above sea level), out[5] distance from the coast (blocks, > 0 inland),
     * out[6] how far inland the stony shore reaches here (blocks from the
     * coast), out[7] how far out to sea (blocks past the face's foot). False
     * where there is no cliff.
     */
    public boolean info(double u, double v, double[] out) {
        return infoG(u + off, v + off, out);
    }

    private boolean infoG(double u, double v, double[] out) {
        double[] o = new double[8];
        double wx = originX + (u + 0.5) * cell, wz = originZ + (v + 0.5) * cell;
        double inland = stonyReach(wx, wz, seed + 87, STONY_INLAND_LO, STONY_INLAND_HI, true);
        if (!locate(u, v, o, inland)) return false;
        out[0] = o[0];
        out[1] = o[6];
        out[2] = o[3];
        out[3] = faceW;
        out[4] = top(u, v, o);
        out[5] = o[1];
        out[6] = inland;
        out[7] = stonyReach(wx, wz, seed + 89, STONY_SEA_LO, STONY_SEA_HI, false);    // always the full 16-24 out to sea
        return true;
    }

    /**
     * How far the stony shore reaches here (blocks, times the xz scale): a
     * regional noise picks a share of the way from 0 to a maximum that itself
     * wanders between lo and hi (the user: inland "random between now and
     * 40-50 meters"); not partial: the maximum itself. Inland, 0 means the
     * old band (the face and STONY_TOP behind it, WorldModel), which always
     * stays.
     */
    private double stonyReach(double wx, double wz, long s, double lo, double hi, boolean partial) {
        double w = 4 * cell;
        double share = partial ? Noise.clamp(0.5 + 0.8 * Noise.simplex(s, wx / w, wz / w), 0, 1) : 1.0;
        double max = lo + (hi - lo) * Noise.clamp(0.5 + 0.8 * Noise.simplex(s + 1, wx / (2 * w), wz / (2 * w)), 0, 1);
        return share * max * settings.xzScale;
    }
}
