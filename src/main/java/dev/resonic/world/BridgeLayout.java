package dev.resonic.world;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The new village bridge's shape (WorldSettings.newBridges; the user designed it
 * with tools/bridge-visualizer.html, 2026-11-28, and that page's "New" style is
 * the reference: this is a port of its archNew and posts). Pure: deck heights,
 * where the arch runs, which columns have a pillar under them and which a
 * lantern, along the bridge (k = s - s0), from the ground and water under it.
 *
 *  - The arch: VillageBridgePiece's sine from bank to bank, rounded to blocks (a
 *    stair of tiers, short near the ends, longer to the top). Gentle: every
 *    one-block rise has at least one flat block after it before the next. Over the
 *    water at least CLEARANCE, and up to MAX_CLEARANCE (3 blocks of air) where it
 *    stays gentle ("dont always guarantee the bridge is 3 blocks higher than the
 *    water, just let it get that high"). The bridge keeps its length if it can;
 *    else the arch starts up to MAX_EXTEND blocks further out on the path each
 *    side ("we should not be going further than 3 blocks inland"); where still
 *    nothing is gentle (a far bank much higher) the least steep is taken, its
 *    steep climbs stairs, and no step is over one block.
 *  - Pillars: under each column where the side beam is two blocks (a column
 *    beside one a level higher), standing in the water, none within PILLAR_SPACE
 *    of another, the river always keeping a gap of BOAT_GAP; mirror images go in or
 *    out together. A rise that cannot have its pillar moves 1 or 2 blocks towards
 *    the middle, or failing that 1 or 2 out, if the deck stays over the water and
 *    the ground and gets no steeper. A bridge of odd length gets a pillar on its
 *    middle block too, if there is room. Stretches of water over MAX_OPEN blocks
 *    with no pillar get pillars spread evenly through them, where they fit.
 *  - Lanterns: a grid from the middle: an odd length one on the middle block, an
 *    even one two with 4 blocks between them; then every LANTERN_STEP blocks to the
 *    ends.
 */
final class BridgeLayout {
    private BridgeLayout() {}

    static final int CLEARANCE = VillageBridgePiece.CLEARANCE, MAX_CLEARANCE = 4, MAX_EXTEND = 3;
    static final int BOAT_GAP = 4, PILLAR_SPACE = 4, LANTERN_STEP = 5, MAX_OPEN = 8;
    /**
     * Path blocks before and after the arch whose ground its ends are at least as
     * high as: the one right before each end. (2 at first: where the path rose
     * again a block further out, the end stood above the block one walks in from,
     * a step too high to walk onto; the user, 2026-11-28, seed 5544252028441637145
     * at -1776 -1366: "one of the banks is too high to walk into".)
     */
    static final int APPROACH_LOOK = 1;
    private static final int[] SHIFTS = {0, 1, 2, -1, -2};

    /** The layout: deck heights (k = 0 .. n-1), the arch's ends, pillar and lantern columns. */
    record Result(int[] deck, int a0, int a1, int[] pillars, int[] lanterns) {}

    /**
     * ground[k]: the highest dry ground across the bridge at k (Integer.MIN_VALUE
     * where all is water), water[k]: water under it, waterTop: the water's top.
     * a0, a1: the arch as tryBridges asked for it (from 3 blocks before the water
     * to 3 after); the path before and after it.
     */
    static Result make(int n, int[] ground, boolean[] water, int waterTop, int a0, int a1) {
        int[] best = null;
        int bestA0 = a0, bestA1 = a1, bestSteep = Integer.MAX_VALUE, bestC = Integer.MAX_VALUE;
        found:
        for (int e = 0; e <= MAX_EXTEND; e++) {
            int b0 = a0 - e, b1 = a1 + e;
            if (b0 < 0 || b1 > n - 1) break;                                   // no room on the path for more
            for (int c = MAX_CLEARANCE; c >= CLEARANCE; c--) {                 // the highest that stays gentle
                int[] d = curve(n, ground, water, waterTop, b0, b1, c);
                int st = steepness(d, b0, b1);
                if (st == 0) { best = d; bestA0 = b0; bestA1 = b1; bestSteep = 0; break found; }
                if (st < bestSteep || st == bestSteep && c < bestC) { best = d; bestA0 = b0; bestA1 = b1; bestSteep = st; bestC = c; }   // ties: the lower arch
            }
        }
        if (best == null) best = curve(n, ground, water, waterTop, a0, a1, CLEARANCE);
        if (bestSteep > 0) noWalls(best, bestA0, bestA1);
        return posts(n, best, ground, water, waterTop, bestA0, bestA1);
    }

    /**
     * Does the bridge stand more than HIGH_GROUND_MARGIN over what its banks and the
     * water need (the higher end of the arch, or MAX_CLEARANCE over the water)? Then
     * it passes over high ground between the banks, which holds it up (seed 2026's
     * taiga village: a 33-block arch climbing a block a column from 81 to 93, about
     * 11 over), and tryBridges refuses it (the user designed bridges that climb in
     * gentle tiers). The margin: the arch's own curve reaches up to 3 over that (all
     * the bridges tools/bridge-visualizer.html can draw, up to 30 blocks of water).
     */
    static final int HIGH_GROUND_MARGIN = 4;

    static boolean overHighGround(Result r, int waterTop) {
        int top = Integer.MIN_VALUE;
        for (int k = r.a0(); k <= r.a1(); k++) top = Math.max(top, r.deck()[k]);
        int need = Math.max(Math.max(r.deck()[r.a0()], r.deck()[r.a1()]), waterTop + MAX_CLEARANCE);
        return top > need + HIGH_GROUND_MARGIN;
    }

    /** VillageBridgePiece's arch from a0 to a1, at least `clearance` over the water; the path on the ground outside. */
    static int[] curve(int n, int[] ground, boolean[] water, int waterTop, int a0, int a1, int clearance) {
        int ya = ground[a0] == Integer.MIN_VALUE ? waterTop : ground[a0], yb = ground[a1] == Integer.MIN_VALUE ? waterTop : ground[a1];
        // An end at least as high as the path just before it (APPROACH_LOOK blocks):
        // in a dip, the arch started below the bank it came from, its first half step
        // lower than the path (the user, 2026-11-28: "if a bridge falls in a valley,
        // they can seem too low ... raise that bridge side height by 1 so the first or
        // last slab is always one step higher than the bank it came from").
        for (int i = 1; i <= APPROACH_LOOK; i++) {
            if (a0 - i >= 0 && ground[a0 - i] != Integer.MIN_VALUE) ya = Math.max(ya, ground[a0 - i]);
            if (a1 + i < n && ground[a1 + i] != Integer.MIN_VALUE) yb = Math.max(yb, ground[a1 + i]);
        }
        int span = Math.max(1, a1 - a0);
        double amp = 1;
        for (int k = a0 + 1; k < a1; k++) {
            if (!water[k]) continue;
            double t = (double) (k - a0) / span, base = ya + (yb - ya) * t;
            amp = Math.max(amp, (waterTop + clearance - base) / Math.max(0.2, Math.sin(Math.PI * t)));
        }
        int[] deck = new int[n];
        for (int k = 0; k < n; k++) {
            int y;
            if (k < a0 || k > a1) {
                y = ground[k] == Integer.MIN_VALUE ? waterTop : ground[k];
            } else {
                double t = (double) (k - a0) / span;
                y = (int) Math.round(ya + (yb - ya) * t + amp * Math.sin(Math.PI * t));
                if (ground[k] != Integer.MIN_VALUE) y = Math.max(y, ground[k]);
                if (water[k]) y = Math.max(y, waterTop + clearance);
            }
            deck[k] = y;
        }
        return deck;
    }

    /** How steep: rises straight after a rise (stairs) count 1, steps of more than a block 100. */
    static int steepness(int[] deck, int a0, int a1) {
        int n = 0;
        for (int k = a0; k < a1; k++) {
            int s = deck[k + 1] - deck[k];
            if (Math.abs(s) > 1) n += 100;
            else if (s != 0 && k + 1 < a1 && deck[k + 2] - deck[k + 1] == s) n++;
        }
        return n;
    }

    /** No step of more than a block: a column more than a block under its neighbour is raised to one under it. */
    static void noWalls(int[] deck, int a0, int a1) {
        for (boolean changed = true; changed; ) {
            changed = false;
            for (int k = a0 + 1; k <= a1; k++) {
                if (deck[k] > deck[k - 1] + 1) { deck[k - 1] = deck[k] - 1; changed = true; }
                if (deck[k - 1] > deck[k] + 1) { deck[k] = deck[k - 1] - 1; changed = true; }
            }
        }
    }

    // ---- pillars and lanterns (the page's posts) -----------------------------------

    private static Result posts(int n, int[] deck0, int[] ground, boolean[] water, int waterTop, int a0, int a1) {
        double mid = (a0 + a1) / 2.0;
        int first = -1, last = -1;
        for (int k = a0; k <= a1; k++) if (water[k]) { if (first < 0) first = k; last = k; }
        int[] deck = deck0.clone();
        List<Integer> pillars = new ArrayList<>();
        if (first >= 0) {
            final int f0 = first, l0 = last;
            int steep0 = steepness(deck, a0, a1);
            List<Integer> cand = new ArrayList<>();
            for (int k = a0; k <= a1; k++) if (up(deck, k, a0, a1) != 0) cand.add(k);
            cand.sort((p, q) -> Math.min(p - a0, a1 - p) != Math.min(q - a0, a1 - q)
                ? Math.min(p - a0, a1 - p) - Math.min(q - a0, a1 - q) : p - q);
            Set<Integer> done = new java.util.HashSet<>();
            for (int k : cand) {
                if (done.contains(k)) continue;
                int m = a0 + a1 - k;
                int[] group = m != k && cand.contains(m) ? new int[] {k, m} : new int[] {k};
                for (int g : group) done.add(g);
                for (int s : SHIFTS) {
                    int[] d = deck;
                    boolean inRange = true;
                    for (int g : group) {
                        d = shifted(d, g, s, a0, a1, mid);
                        if (d == null) { inRange = false; break; }
                    }
                    if (!inRange) continue;
                    int[] at = new int[group.length];
                    for (int i = 0; i < group.length; i++) at[i] = group[i] + inner(group[i], mid) * s;   // the rise's lower column after the move
                    if (s != 0 && !deckOk(d, ground, water, waterTop, a0, a1, steep0)) continue;
                    boolean ok = true;
                    for (int c : at) if (c < a0 || c > a1 || !water[c] || up(d, c, a0, a1) == 0) ok = false;
                    if (!ok) continue;
                    for (int c : at) for (int p : pillars) if (Math.abs(p - c) <= PILLAR_SPACE) ok = false;
                    if (at.length == 2 && Math.abs(at[0] - at[1]) <= PILLAR_SPACE) ok = false;
                    List<Integer> with = new ArrayList<>(pillars);
                    for (int c : at) with.add(c);
                    if (!ok || !boatOk(with, f0, l0)) continue;
                    deck = d;
                    for (int c : at) pillars.add(c);
                    break;
                }
            }
            // A bridge of odd length: its middle block, if there is room. Then long open
            // stretches filled (fill). If the middle pillar leaves stretches either side
            // that cannot be filled and the bridge without it can (25 blocks of water,
            // banks 4 to 8 high: two 10-block stretches, 3 pillars where 23 blocks had 5),
            // the one that leaves the shorter longest stretch.
            List<Integer> result = fill(pillars, water, f0, l0, a0, a1);
            if ((a0 + a1) % 2 == 0) {
                int centre = (a0 + a1) / 2;
                boolean room = water[centre];
                for (int p : pillars) if (Math.abs(p - centre) <= PILLAR_SPACE) room = false;
                List<Integer> with = new ArrayList<>(pillars);
                with.add(centre);
                if (room && boatOk(with, f0, l0)) {
                    List<Integer> withCentre = fill(with, water, f0, l0, a0, a1);
                    if (openest(withCentre, water, f0, l0) <= MAX_OPEN || openest(withCentre, water, f0, l0) <= openest(result, water, f0, l0))
                        result = withCentre;
                }
            }
            pillars = result;
        }
        pillars.sort(Integer::compare);
        // Lanterns: a grid from the middle, every LANTERN_STEP blocks to the ends.
        Set<Integer> lanterns = new LinkedHashSet<>();
        double start = (a0 + a1) % 2 == 0 ? mid : mid - LANTERN_STEP / 2.0;    // even length: 2.5 either side of the middle
        for (double k = start; k >= a0; k -= LANTERN_STEP) {
            lanterns.add((int) k);
            lanterns.add(a0 + a1 - (int) k);
        }
        int[] lt = lanterns.stream().filter(k -> k >= a0 && k <= a1).sorted().mapToInt(Integer::intValue).toArray();
        return new Result(deck, a0, a1, pillars.stream().mapToInt(Integer::intValue).toArray(), lt);
    }

    /**
     * Long open stretches filled (the user, of 24 blocks of water with banks 8 high,
     * pillars only by the banks: "wasnt there a rule about not leaving too much of the
     * bridge without pillars?"): where over MAX_OPEN blocks of water lie between two
     * pillars (or a pillar and the bank), the fewest pillars that leave none longer,
     * spread evenly, each gap BOAT_GAP or wider. Rounded away from the gap's middle, so
     * the biggest gap is there ("make a 5-6-5 gap") and mirror-image gaps mirror; a gap
     * round the middle of an even bridge gets them in pairs. A new sorted list.
     */
    private static List<Integer> fill(List<Integer> base, boolean[] water, int first, int last, int a0, int a1) {
        List<Integer> ps = new ArrayList<>(base);
        ps.sort(Integer::compare);
        List<Integer> walls = new ArrayList<>();
        walls.add(first - 1);
        for (int p : ps) if (water[p]) walls.add(p);
        walls.add(last + 1);
        for (int i = 1; i < walls.size(); i++) {
            int lo = walls.get(i - 1), hi = walls.get(i), g = hi - lo - 1;
            double gm = (lo + hi) / 2.0;
            if (g <= MAX_OPEN) continue;
            for (int m = 1; (double) (g - m) / (m + 1) >= BOAT_GAP; m++) {
                if ((lo + hi) % 2 != 0 && m % 2 == 1 && lo + hi == a0 + a1) continue;   // round the middle of an even bridge: pairs
                if ((double) (g - m) / (m + 1) > MAX_OPEN) continue;
                int[] all = new int[m + 2];
                all[0] = lo;
                all[m + 1] = hi;
                boolean whole = true;
                for (int j = 1; j <= m; j++) {
                    double x = lo + (double) (hi - lo) * j / (m + 1);
                    double r = x < gm ? Math.floor(x + 1e-9) : x > gm ? Math.ceil(x - 1e-9) : x;
                    if (r != Math.rint(r)) whole = false;
                    all[j] = (int) r;
                }
                boolean wide = true;
                for (int j = 1; j < all.length; j++) if (all[j] - all[j - 1] - 1 < BOAT_GAP) wide = false;
                if (whole && wide) { for (int j = 1; j <= m; j++) ps.add(all[j]); break; }
            }
        }
        ps.sort(Integer::compare);
        return ps;
    }

    /** The longest stretch of water (first .. last) left without a pillar. */
    private static int openest(List<Integer> ps, boolean[] water, int first, int last) {
        List<Integer> walls = new ArrayList<>();
        walls.add(first - 1);
        for (int p : ps) if (water[p]) walls.add(p);
        walls.add(last + 1);
        walls.sort(Integer::compare);
        int m = 0;
        for (int i = 1; i < walls.size(); i++) m = Math.max(m, walls.get(i) - walls.get(i - 1) - 1);
        return m;
    }

    private static int inner(int k, double mid) {
        return k < mid ? 1 : -1;                                               // towards the middle
    }

    /** Which side the column a level up is on (+1, -1), 0 if neither: k is the lower column of a rise. */
    static int up(int[] deck, int k, int a0, int a1) {
        if (k + 1 <= a1 && deck[k + 1] == deck[k] + 1) return 1;
        if (k - 1 >= a0 && deck[k - 1] == deck[k] + 1) return -1;
        return 0;
    }

    /**
     * The deck with the rise at k moved s blocks towards the middle (s < 0: away
     * from it): towards its higher side the columns it passes are lowered a level,
     * away from it they are raised. Null if that runs off the arch.
     */
    private static int[] shifted(int[] deck, int k, int s, int a0, int a1, double mid) {
        int[] d = deck.clone();
        int h = up(deck, k, a0, a1), t = Integer.signum(s) * inner(k, mid), n = Math.abs(s);
        if (s == 0 || h == 0) return d;
        if (t == h) {
            for (int i = 1; i <= n; i++) { int j = k + h * i; if (j < a0 || j > a1) return null; d[j] -= 1; }
        } else {
            for (int i = 0; i < n; i++) { int j = k - h * i; if (j < a0 || j > a1) return null; d[j] += 1; }
        }
        return d;
    }

    /** Room for a moved rise: the deck still over the water and the ground, and no steeper than it was. */
    private static boolean deckOk(int[] d, int[] ground, boolean[] water, int waterTop, int a0, int a1, int steep0) {
        for (int k = a0; k <= a1; k++) {
            if (water[k] && d[k] < waterTop + CLEARANCE) return false;
            if (ground[k] != Integer.MIN_VALUE && d[k] < ground[k]) return false;
        }
        return steepness(d, a0, a1) <= steep0;
    }

    /** The river (first .. last) keeps a gap of BOAT_GAP somewhere between pillars and banks. */
    private static boolean boatOk(List<Integer> ps, int first, int last) {
        List<Integer> s = new ArrayList<>(ps);
        s.sort(Integer::compare);
        int prev = first - 1, best = 0;
        for (int k : s) { best = Math.max(best, k - prev - 1); prev = k; }
        return Math.max(best, last - prev) >= BOAT_GAP;
    }
}
