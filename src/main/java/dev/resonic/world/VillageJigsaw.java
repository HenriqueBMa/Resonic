package dev.resonic.world;

import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import core.util.Hash;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.JigsawBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.templatesystem.LiquidSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/**
 * Village layout round rivers (the user, 2026-11-27, after several rounds of
 * patching villages after the fact: "i think it would be easier for us to
 * entirely redo village generation"). The rules, as asked:
 *
 *  1. "when it attempts to generate within 2 meters of any river, dont let
 *     it, this includes paths and everything": a piece (street or building)
 *     with inland water within NO_WATER blocks of its box is refused
 *     (allowed; JigsawPlacerMixin adds it to vanilla's "does it fit" test, so
 *     vanilla just tries its next piece, turn or joint).
 *  2. "remember what has been placed and what has not so no 2 pieces of the
 *     village get split": vanilla only grows a village from pieces it has
 *     placed, and with rule 1 no piece reaches over water, so the only way
 *     across is rule 3. The village remembers which SIDES it stands on: the
 *     dry land round it in parts the water splits (Sides).
 *  3. "villages can have 2-3 bridges, once it reaches a river, run the check:
 *     do i have a remaining bridge? do I not already have access to that
 *     side? if both of these pass, build the bridge and allow generation to
 *     follow on from the other side": after vanilla has tried a street's
 *     connectors (JigsawPlacerMixin, at the end of tryPlacingChildren), a
 *     straight street whose forward connector stayed open with water ahead
 *     (within NEAR_LAND blocks) has reached a river (tryBridge). If the
 *     village has a bridge left (2 or 3, fixed by its seed and place) and the
 *     land past the water is a side it does not stand on yet, a bridge piece
 *     (VillageBridgePiece) is laid over the water and the same street is laid
 *     again on the far bank, from where the village grows on.
 *
 * Everything comes from the pieces and the terrain model: the same seed gives
 * the same village. A Recorder (VillageSim) may watch the decisions.
 * New worlds only (WorldSettings.villageBridges).
 */
public final class VillageJigsaw {
    private VillageJigsaw() {}

    /** No piece within this many blocks of inland water. */
    static final int NO_WATER = 2;
    /** A street reaches a river if water starts within this many blocks of its open end. */
    static final int NEAR_LAND = 6;
    /** How far ahead of a street's open end water counts as a river it reached (blocks); the street is laid on up to it. */
    static final int LOOK_AHEAD = 64;   // was 40 (more tries at bridges, the user, 2026-11-27)
    /** Widest water a bridge crosses (blocks). */
    static final int BRIDGE_MAX_WATER = 24;
    /** The widest water a new-style bridge crosses (blocks; the user, 2026-11-28: "let bridges go up to 30 blocks"). */
    static final int NEW_BRIDGE_MAX_WATER = 30;
    /** The farthest past the water a bridge's path runs before the far street (blocks; shortBridgePaths). */
    static final int FAR_PATH_MAX = 10;
    /** How far round the first piece the sides are worked out (blocks). */
    static final int SIDES_REACH = 128;
    /** Half the width of a bridge (blocks): 3 wide. */
    static final int HALF_WIDTH = 1;

    /** One village being laid out. */
    public static final class Village {
        final WorldModel model;
        /**
         * Bridges the village may have now: 1 + one per 10 buildings, rounded
         * up (the user, 2026-11-27: "how many bridges a town can make should be
         * = 1 + ceil(building/10)"). It was 2 or 3, fixed by the seed.
         */
        public int maxBridges() { return 1 + (houses + 9) / 10; }
        int bridges;
        final Sides sides;
        final Set<Integer> reached = new HashSet<>();
        /** The bridges laid, side to side (for a second way across: secondBridge). */
        final List<Link> links = new ArrayList<>();
        /** Their boxes, paths included (no bridge crosses another). */
        final List<BoundingBox> bridgeBoxes = new ArrayList<>();
        /** The village's street pieces' boxes (a bridge may land on one and join it). */
        final List<BoundingBox> streetBoxes = new ArrayList<>();
        final String wood;
        /** A straight street the village has laid (two connectors facing apart on one line): laid again, turned, toward rivers. */
        StructurePoolElement straight;
        int straightArea;
        /** Boxes of the pieces laid so far (for the recorder's reasons). */
        final List<BoundingBox> placed = new ArrayList<>();
        /** ... of them the buildings (no bridge or path through them). */
        final List<BoundingBox> buildings = new ArrayList<>();
        final VillageSim.Recorder rec = VillageSim.recorder();
        /** The pieces' templates (their connectors, for the cost of growing from them). */
        StructureTemplateManager templates;
        /** Pieces waiting to grow, with the priority they wait at. */
        public final java.util.IdentityHashMap<PoolElementStructurePiece, Queued> queued = new java.util.IdentityHashMap<>();
        /** Buildings placed so far (rigid pieces over VillageBridges.HOUSE_MIN_AREA columns): BUILDING_W each on every cost. */
        int houses;
        /** Pieces dead-end pruning must keep: the streets at each end of a bridge (prune). */
        public final Set<PoolElementStructurePiece> keep = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        /** What each piece's current call may grow (turn sets it, the jigsaw filter reads it, the end of the call clears it). */
        public final java.util.IdentityHashMap<PoolElementStructurePiece, Allow> allow = new java.util.IdentityHashMap<>();
        /** Set by turn: a piece to put back in vanilla's queue (its other ways out), at its priority. */
        public Queued requeue;
        /** The class of vanilla's queue entries (learnt from the first one queued), to make one for the first piece. */
        Class<?> stateClass;
        /** Streets a building took the land of (takeOut): if still in vanilla's queue, they are skipped. */
        final Set<PoolElementStructurePiece> removed = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        /** Homes and workplaces placed (buildingKind), kept by turns. */
        int homes, works;
        /** Farms placed (job sites too: houseOrder's JOB_LEAD cap). */
        int farms;
        /** A spot was capped for reaching STOP_COST (for the recorder's wording). */
        boolean stopped;
        /** A dropped spot is being capped (end caps only, no bridges from it). */
        public boolean capping;
        /** Dead-end streets prune has taken out. */
        int prunedStreets;
        /** Pieces placed so far (allowed counts them): the clock dead-end pruning runs on. */
        public int count;
        /** The count prune last ran at, and whether a street on pruned land just had its turn (prune again now). */
        public int prunedAt = -1;
        public boolean pruneDue;
        /** For each street of no use (prune): the count at which it became so. */
        final java.util.IdentityHashMap<PoolElementStructurePiece, Integer> deadSince = new java.util.IdentityHashMap<>();
        /** For each piece: the count when prune first saw it (about when it was placed). */
        final java.util.IdentityHashMap<PoolElementStructurePiece, Integer> born = new java.util.IdentityHashMap<>();
        /** Land streets were pruned from, and the count then (streets laid on it later are on probation). */
        final List<PrunedLand> prunedLand = new ArrayList<>();

        /** The block its bridges' paths are laid in (VillageBridges.pathFor). */
        String path = "dirt_path";

        Village(WorldModel model, int x, int z, String wood) {
            this.model = model;
            this.sides = new Sides(model, x, z, SIDES_REACH);
            this.wood = wood;
            if (rec != null) rec.start(this);
        }
    }

    /**
     * Bridges laid while a structure is generated on this thread, added to it
     * when it is done (StructureMixin): the jigsaw's own list takes only its
     * own pieces.
     */
    private static final ThreadLocal<List<net.minecraft.world.level.levelgen.structure.StructurePiece>> PENDING =
        ThreadLocal.withInitial(ArrayList::new);

    public static List<net.minecraft.world.level.levelgen.structure.StructurePiece> pendingBridges() {
        return PENDING.get();
    }

    // ---------------------------------------------------------------------
    // Growth order (the user, 2026-11-27: "punish expansions onto steeper
    // terrain, make them more unlikely and a last case resort / incentivize
    // building closer to bodies of water / ... / Im thinking about something
    // kinda like A*").
    //
    // Vanilla grows a village breadth first: every placed piece waits in a
    // queue (all at one priority in villages) and grows its connectors in turn.
    // Here each waiting piece gets a cost, and the cheapest grows next (best
    // first, as A* without a goal):
    //   cost = distance on foot from the centre / FOOT_PER (A*'s g: keeps the
    //          village compact; steps from the centre at first)
    //        + slope + water distance (A*'s h: what the ground ahead looks
    //          like), over the land ahead of the piece's open ways out, where
    //          what it grows will stand (cost)
    //        + BUILDING_W per building the village has placed (the same for
    //          every spot at a time, so it orders nothing; it raises all
    //          costs as the village grows, toward STOP_COST: "add 1 cost
    //          globally per building placed down").
    // The order matters because pieces take space: whatever grows first gets
    // the land, so cheap ground fills up before costly ground is tried.
    //  - Steep ground (gradient over STEEP_GRAD) is a last resort: such pieces
    //    wait behind all others, and grow only if the village is still under
    //    LAST_RESORT_PIECES pieces by then; otherwise their street gets end
    //    caps only (JigsawPlacerMixin lays it out at the last depth).
    //  - Once the cheapest spot waiting costs STOP_COST (and the village has
    //    STOP_MIN_PIECES pieces), the village stops: every spot left gets end
    //    caps only. Below that, a spot costing over END_FROM may end by
    //    chance, the likelier the dearer.
    // Rejected: failure heat (spots where builds had failed cost more for a
    // while, and pieces whose cost rose while waiting were put back in the
    // queue; the user took it out, 2026-11-27: "remove recent failures
    // nearby"); a fixed piece budget for all villages (vanilla villages vary
    // in size); steering which piece is chosen at a connector (vanilla's pools
    // and weights stay).
    // ---------------------------------------------------------------------

    // DEPTH_W was 4; the user, 2026-11-27: "punish less depth from center +1 per step only".
    // SLOPE_W was 40; the user, 2026-11-27: "punish slopes and changes of elevation harder, 4x harder".
    // WATER_W was 10; the user, 2026-11-27: "double it", "double the max water cost again to 40",
    // then "double the max again / halve the rate per meter" (80 over 128 blocks: 0.625 a block).
    // DEPTH_W then 1 -> 0.5 (the user, 2026-11-27: "let steps from the center count half as much").
    // Steps from the centre then gave way to the distance on foot from it, per FOOT_PER blocks (the user,
    // 2026-11-27: "dont punish steps from center but rather, distance on foot from center divided by 20").
    // FOOT_PER then 10 (the user: "distance/10 instead of /20").
    static final double FOOT_PER = 10, SLOPE_W = 160, WATER_W = 80, BUILDING_W = 1;
    /** Rise per block (averaged round a piece) above which the ground is steep: a last resort. */
    static final double STEEP_GRAD = 0.6;
    /** The village stops growing once the cheapest spot waiting costs this much. */
    static final double STOP_COST = 100;
    /** ...but not before it has this many pieces. */
    static final int STOP_MIN_PIECES = 40;
    /** A spot costing more than this may end by chance (none at this cost, certain at STOP_COST). */
    static final double END_FROM = 70;   // was 40 (a hilly taiga village shrank to 45 pieces; the user: "Start at 60"), then 60 (the user: "at cost 70 instead of 60")
    /** Steep pieces grow only while the village has fewer pieces than this. */
    static final int LAST_RESORT_PIECES = 40;
    /** Blocks from water over which the water cost climbs to WATER_W. */
    static final int WATER_CAP = 128;
    /** Sides.dist value for no water within the village's reach. */
    static final int NO_WATER_NEAR = 30_000;
    /** Blocks round a piece's box that its cost looks at. */
    static final int LOOK = 6;

    /** A street way out of a piece: the column in front of its connector, and the way it faces. */
    record Exit(BlockPos front, Direction f) {}

    /**
     * A piece waiting to grow: vanilla's queue entry, its depth, its street
     * ways out not grown yet, and whether its other connectors (house slots,
     * villagers, decor) have had their turn. Each way out is its own step,
     * at its own cost (the user, 2026-11-27: a town centre's path climbed the
     * hill to the north while the way east, smoother and nearer the river,
     * was there: "This sort of path should not exist unless there is no other
     * flatter option"). Vanilla grows all of a piece's connectors at once.
     */
    public static final class Queued {
        Object state;
        int priority;
        final int depth;
        final List<Exit> exits;
        boolean othersDone;
        /** The cost of its cheapest way out (or of itself, with none): what its place in the queue rests on. */
        Cost cost;
        Queued(Object state, int depth, List<Exit> exits) { this.state = state; this.depth = depth; this.exits = exits; }
        public Object state() { return state; }
        public void state(Object s) { state = s; }
        public int priority() { return priority; }
    }

    /** What one call of vanilla's tryPlacingChildren for a piece may grow: these street ways out, and its other connectors or not. */
    public record Allow(Set<BlockPos> fronts, boolean others) {
        public boolean lets(StructureTemplate.JigsawBlockInfo j) {
            Direction f = JigsawBlock.getFrontFacing(j.info().state());
            return isExitPool(j) && !f.getAxis().isVertical() ? fronts.contains(j.info().pos().relative(f)) : others;
        }
    }

    static boolean isExitPool(StructureTemplate.JigsawBlockInfo j) {
        return j.pool().identifier().getPath().contains("streets");
    }

    /** The piece's street ways out not yet taken: sideways street connectors whose front lies outside it and outside every piece placed. */
    static List<Exit> streetExits(Village v, PoolElementStructurePiece piece) {
        List<Exit> out = new ArrayList<>();
        BoundingBox box = piece.getBoundingBox();
        for (StructureTemplate.JigsawBlockInfo j : piece.getElement().getShuffledJigsawBlocks(v.templates, piece.getPosition(), piece.getRotation(), RandomSource.create(0L))) {
            Direction f = JigsawBlock.getFrontFacing(j.info().state());
            if (f.getAxis().isVertical() || !isExitPool(j)) continue;
            BlockPos front = j.info().pos().relative(f);
            if (box.isInside(front) || taken(v, front)) continue;
            out.add(new Exit(front, f));
        }
        return out;
    }

    /** What growing one way out costs: the land ahead of it (AHEAD_DEPTH deep, AHEAD_HALF to each side). */
    static Cost exitCost(Village v, Exit e, int depth) {
        Direction side = e.f.getClockWise();
        BoundingBox ahead = BoundingBox.fromCorners(e.front.relative(side, -AHEAD_HALF), e.front.relative(e.f, AHEAD_DEPTH - 1).relative(side, AHEAD_HALF));
        double[] acc = new double[2];
        slope(v.model, ahead, acc);
        return new Cost(acc[1] == 0 ? 0 : acc[0] / acc[1], v.sides.waterDist(ahead), footFromCentre(v, e.front), v.houses, 1);
    }

    /** Blocks on foot from the town centre's middle to p (walk, over the village's bridges); straight along x and z if there is no way yet. */
    static int footFromCentre(Village v, BlockPos p) {
        if (v.placed.isEmpty()) return 0;
        BlockPos c = v.placed.get(0).getCenter();
        int d = walk(v, c, p, v.links);
        return d == Integer.MAX_VALUE ? walk(c, p) : d;
    }

    /** Refreshes q's ways out (dropping those taken since) and returns the cheapest's index, or -1 with none; sets q.cost and q.priority. */
    private static int cheapest(Village v, PoolElementStructurePiece piece, Queued q) {
        q.exits.removeIf(e -> taken(v, e.front));
        int best = -1;
        Cost bc = null;
        for (int i = 0; i < q.exits.size(); i++) {
            Cost c = exitCost(v, q.exits.get(i), q.depth);
            if (bc == null || c.priority() > bc.priority()) { bc = c; best = i; }
        }
        q.cost = bc != null ? bc : cost(v, piece, q.depth);
        q.priority = q.cost.priority();
        return best;
    }

    /**
     * A piece's cost and its parts (for the recorder). Water: each block from
     * the nearest water (river, lake or sea) costs WATER_W / WATER_CAP, up to
     * WATER_W; no water within reach of the village costs the whole WATER_W,
     * so villages far from water stay smaller (the user, 2026-11-27).
     * Rejected (tried the same day): counting from the closest the village
     * itself had got to water, so dry savannas and deserts paid nothing; the
     * user took it back: "villages without bodies of water nearby will be
     * smaller". `buildings`: the village's buildings so far (BUILDING_W each).
     */
    record Cost(double gradient, int waterDist, int foot, int buildings, int exits) {
        boolean steep() { return gradient > STEEP_GRAD; }
        double waterCost() {
            return WATER_W * Math.min(WATER_CAP, waterDist) / WATER_CAP;
        }
        /** The spot's own cost: what orders the queue. */
        double local() {
            return foot / FOOT_PER + SLOPE_W * gradient + waterCost();
        }
        double total() {
            return local() + BUILDING_W * buildings;
        }
        /** The same spot with the village's building count now. */
        Cost now(Village v) {
            return new Cost(gradient, waterDist, foot, v.houses, exits);
        }
        /** Vanilla's queue grows the highest priority first. */
        int priority() { return -(int) Math.round(local() * 10) - (steep() ? 1_000_000 : 0); }
        String describe() {
            return String.format(java.util.Locale.ROOT, "cost %.1f (%s): %d blocks on foot from the centre (%.1f), slope %.2f (%.1f)%s, water %s (%.1f), buildings %d (%.0f)",
                total(), exits > 0 ? "ahead of " + exits + " way" + (exits == 1 ? "" : "s") + " out" : "round itself",
                foot, foot / FOOT_PER, gradient, SLOPE_W * gradient, steep() ? " STEEP" : "",
                waterDist >= NO_WATER_NEAR ? "none near" : waterDist + " blocks", waterCost(), buildings, BUILDING_W * buildings);
        }
    }

    /** The land ahead of a way out that its cost looks at: this deep, this far to each side (blocks): a street piece's length and width. */
    static final int AHEAD_DEPTH = 16, AHEAD_HALF = 8;

    /**
     * What growing from `piece` costs: measured where the growth goes, the
     * land ahead of its open ways out (the user, 2026-11-27: "measure where
     * the cost of the expansion that you are doing"), not round the piece
     * itself as at first (a street on flat ground with its ways out facing a
     * hill ranked cheap). A way out is a sideways connector whose front lies
     * outside the piece and outside every piece placed (not the one it hangs
     * from, nor one taken since); its land is AHEAD_DEPTH deep and AHEAD_HALF
     * to each side. Slope: the average over all of it; water: its nearest
     * point. A piece with no way out (most houses, villagers, decor) grows
     * nothing; it is measured round itself (box + LOOK), as before.
     */
    static Cost cost(Village v, PoolElementStructurePiece piece, int depth) {
        BoundingBox box = piece.getBoundingBox();
        double[] acc = new double[2];                                          // slope sum, samples
        int water = NO_WATER_NEAR, exits = 0;
        for (StructureTemplate.JigsawBlockInfo j : piece.getElement().getShuffledJigsawBlocks(v.templates, piece.getPosition(), piece.getRotation(), RandomSource.create(0L))) {
            Direction f = JigsawBlock.getFrontFacing(j.info().state());
            if (f.getAxis().isVertical()) continue;
            BlockPos front = j.info().pos().relative(f);
            if (box.isInside(front) || taken(v, front)) continue;
            Direction side = f.getClockWise();
            BoundingBox ahead = BoundingBox.fromCorners(front.relative(side, -AHEAD_HALF), front.relative(f, AHEAD_DEPTH - 1).relative(side, AHEAD_HALF));
            slope(v.model, ahead, acc);
            water = Math.min(water, v.sides.waterDist(ahead));
            exits++;
        }
        if (exits == 0) {
            BoundingBox a = box.inflatedBy(LOOK, 0, LOOK);
            slope(v.model, a, acc);
            water = v.sides.waterDist(a);
        }
        return new Cost(acc[1] == 0 ? 0 : acc[0] / acc[1], water, footFromCentre(v, box.getCenter()), v.houses, exits);
    }

    /** Column (x, z) at the front of a connector is inside a piece the village has placed. */
    private static boolean taken(Village v, BlockPos p) {
        for (BoundingBox b : v.placed) if (b.isInside(p)) return true;
        return false;
    }

    /** Blocks inward from a street's side checked for buildings before a bridge path leaves there (tryBridges). */
    static final int SIDE_IN = 3;

    /** Does a village building stand on any of the n columns from p (counted) along d? (Heights ignored.) */
    private static boolean buildingIn(Village v, BlockPos p, Direction d, int n) {
        for (int k = 0; k < n; k++) {
            int x = p.getX() + d.getStepX() * k, z = p.getZ() + d.getStepZ() * k;
            for (BoundingBox b : v.buildings)
                if (!small(b) && x >= b.minX() && x <= b.maxX() && z >= b.minZ() && z <= b.maxZ()) return true;
        }
        return false;
    }

    /** Adds the rise per block over dry ground in a (sampled every 2 blocks) to acc {sum, samples}. */
    static void slope(WorldModel model, BoundingBox a, double[] acc) {
        for (int z = a.minZ(); z + 2 <= a.maxZ(); z += 2) for (int x = a.minX(); x + 2 <= a.maxX(); x += 2) {
            int h = groundOrMin(model, x, z), hx = groundOrMin(model, x + 2, z), hz = groundOrMin(model, x, z + 2);
            if (h == Integer.MIN_VALUE || hx == Integer.MIN_VALUE || hz == Integer.MIN_VALUE) continue;
            acc[0] += (Math.abs(hx - h) + Math.abs(hz - h)) / 4.0;
            acc[1]++;
        }
    }

    /** Ground height of a dry column; MIN_VALUE for water. */
    private static int groundOrMin(WorldModel model, int x, int z) {
        ColumnPatch p = model.chunk(x >> 4, z >> 4);
        int i = p.index(x, z);
        return p.hasWater(i) ? Integer.MIN_VALUE : p.groundY[i];
    }

    /** Vanilla queues a new piece to grow later: the priority it waits at (its cheapest way out's). */
    public static int queue(Village v, PoolElementStructurePiece piece, Object state, int depth) {
        if (v.stateClass == null && state != null) v.stateClass = state.getClass();
        Queued q = new Queued(state, depth, streetExits(v, piece));
        cheapest(v, piece, q);
        v.queued.put(piece, q);
        return q.priority;
    }

    /** The first piece is laid out by vanilla directly, not queued: it waits like any other (its state comes later, startState). */
    public static void queueFirst(Village v, PoolElementStructurePiece first) {
        Queued q = new Queued(null, 0, streetExits(v, first));
        cheapest(v, first, q);
        v.queued.put(first, q);
    }

    /** Vanilla's queue entry for the first piece, made like the ones vanilla makes (their class is learnt from the first queued). */
    public static Object startState(Village v, PoolElementStructurePiece first, Object free) {
        if (v.stateClass == null) return null;
        try {
            java.lang.reflect.Constructor<?> c = v.stateClass.getDeclaredConstructors()[0];
            c.setAccessible(true);
            return c.newInstance(first, free, 0);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** How many other waiting pieces the recorder shows beside each decision. */
    static final int RIVALS_SHOWN = 8;

    /** The cheapest other pieces waiting (for the recorder): {box, cost (buildings as now), "kind: element"}, best first. */
    private static List<Object[]> rivals(Village v) {
        List<java.util.Map.Entry<PoolElementStructurePiece, Queued>> all = new ArrayList<>(v.queued.entrySet());
        all.sort((a, b) -> Integer.compare(b.getValue().priority, a.getValue().priority));
        List<Object[]> out = new ArrayList<>();
        for (int k = 0; k < Math.min(RIVALS_SHOWN, all.size()); k++) {
            PoolElementStructurePiece p = all.get(k).getKey();
            out.add(new Object[] {p.getBoundingBox(), all.get(k).getValue().cost.now(v), kindOf(p) + ": " + p.getElement()});
        }
        return out;
    }

    /** What to do with a piece about to grow. */
    public enum Turn { GROW, DROP, SKIP }

    /**
     * A queued piece's turn has come: grow it, or drop it (the village has
     * reached STOP_COST, or the piece is steep and the village big enough).
     * Pieces not queued here (the first piece, far-bank streets) always
     * grow. `pieces`: the village's piece count so far.
     */
    public static Turn turn(Village v, PoolElementStructurePiece piece, int pieces) {
        v.requeue = null;
        if (v.capping) return Turn.GROW;                                       // the end-caps pass of a dropped way out
        if (v.removed.contains(piece)) return Turn.SKIP;                       // a building took its land (takeOut)
        Queued q = v.queued.get(piece);
        if (q == null) return Turn.GROW;                                       // far-bank streets: all at once
        int i = cheapest(v, piece, q);
        if (i < 0 && q.othersDone) { v.queued.remove(piece); return Turn.SKIP; }   // nothing left to grow
        Exit ex = i >= 0 ? q.exits.remove(i) : null;
        boolean others = !q.othersDone;
        q.othersDone = true;
        if (q.exits.isEmpty()) v.queued.remove(piece);
        else { cheapest(v, piece, q); v.requeue = q; }                         // its other ways out wait their turn
        Cost c = ex != null ? exitCost(v, ex, q.depth) : cost(v, piece, q.depth);
        v.allow.put(piece, new Allow(ex != null ? Set.of(ex.front) : Set.of(), others));
        BoundingBox b = ex != null ? aheadBox(ex) : piece.getBoundingBox();
        String name = kindOf(piece) + ": " + piece.getElement() + (ex != null ? " (way out at " + ex.front.getX() + " " + ex.front.getZ() + ")" : "");
        Turn t = decide(v, piece, pieces, c, b, name);
        if (t == Turn.DROP && v.stopped) {                                     // the village is done: every way out of it capped now
            Set<BlockPos> all = new HashSet<>();
            if (ex != null) all.add(ex.front);
            for (Exit e : q.exits) all.add(e.front);
            v.allow.put(piece, new Allow(all, false));
            v.queued.remove(piece);
            v.requeue = null;
        } else if (t == Turn.DROP && others) {
            // This way out ends, but the piece's house slots have not had their
            // turn: they grow now (the way out stays open, with no end cap).
            v.allow.put(piece, new Allow(Set.of(), true));
            return Turn.GROW;
        }
        return t;
    }

    /** The land a way out's cost looked at (for the recorder). */
    static BoundingBox aheadBox(Exit e) {
        Direction side = e.f.getClockWise();
        return BoundingBox.fromCorners(e.front.relative(side, -AHEAD_HALF), e.front.relative(e.f, AHEAD_DEPTH - 1).relative(side, AHEAD_HALF));
    }

    /** Grow, or end here (end caps only): the stop at STOP_COST, steep ground, or the chance ending; recorded. */
    private static Turn decide(Village v, PoolElementStructurePiece piece, int pieces, Cost c, BoundingBox b, String name) {
        // The queue hands out the cheapest spot first, so once the one whose
        // turn it is costs STOP_COST or more, the village is done growing
        // (the user, 2026-11-27: "stop when minimum cost reaches 100"): that
        // spot and every one after it only get end caps; not before the
        // village has STOP_MIN_PIECES pieces (a hilly taiga village stopped at
        // 19: "the taiga village died cause the most promising spots got
        // terminated early").
        if (pieces >= STOP_MIN_PIECES && c.total() >= STOP_COST) {
            if (v.rec != null) v.rec.node("drop", b, String.format(java.util.Locale.ROOT,
                (v.stopped ? "Not grown" : "Stopped growing") + ": the cheapest spot waiting costs %.1f, at or over %.0f, so it only gets end caps",
                c.total(), STOP_COST), c, rivals(v), name);
            v.stopped = true;
            return Turn.DROP;
        }
        if (c.steep() && pieces >= LAST_RESORT_PIECES) {
            if (v.rec != null) v.rec.node("drop", b, String.format(java.util.Locale.ROOT,
                "Dropped: steep ground (rises %.2f per block, steep is over %.1f) and the village already has %d pieces (steep ground only grows under %d)",
                c.gradient(), STEEP_GRAD, pieces, LAST_RESORT_PIECES), c, rivals(v), name);
            return Turn.DROP;
        }
        // A costly spot may end here (end caps only), the likelier the dearer:
        // from 0 at END_FROM to 1 at STOP_COST (the user, 2026-11-27: "make
        // termination spots more likely to appear at higher costs", after a
        // plains village built many houses paying +50 for water while river
        // banks nearby stayed empty). Drawn from the world seed and the spot,
        // so the same village comes out every time; not before the village has
        // STOP_MIN_PIECES pieces.
        double chance = Math.max(0, Math.min(1, (c.total() - END_FROM) / (STOP_COST - END_FROM)));
        if (pieces >= STOP_MIN_PIECES && chance > 0
            && Hash.unit(Hash.of(v.model.seed ^ 0x454E44L, b.minX(), b.minY(), b.minZ())) < chance) {
            if (v.rec != null) v.rec.node("drop", b, String.format(java.util.Locale.ROOT,
                "Ended here: costs %.1f, so a %.0f%% chance to end (0%% at %.0f, 100%% at %.0f), and it came up",
                c.total(), chance * 100, END_FROM, STOP_COST), c, rivals(v), name);
            return Turn.DROP;
        }
        if (v.rec != null) {
            List<Object[]> r = rivals(v);
            String why = r.isEmpty() ? "Grown: the only spot waiting"
                : c.steep() ? String.format(java.util.Locale.ROOT, "Grown as a last resort: steep, but every flatter spot is done and the village has only %d pieces", pieces)
                : String.format(java.util.Locale.ROOT, "Grown: cheapest of %d waiting spots (cost %.1f; next in line %.1f)",
                    v.queued.size() + 1, c.total(), ((Cost) r.get(0)[1]).total());
            if (c.exits() > 0) why += "; this way out only, the piece's others wait their own turn";
            v.rec.node("grow", b, why, c, r, name);
        }
        return Turn.GROW;
    }

    // ---------------------------------------------------------------------
    // Pieces on the same land at different heights (the user, 2026-11-27).
    // Vanilla tests room in 3D, so on hills a street laid a few blocks above
    // a plaza or a lot counts as clear of it and runs across it. A footprint
    // test at every height was tried and taken back ("go back to how it was
    // before"); then: "When deciding whether to place a building that is
    // overlapping with a street, cant u check if removing those streets is
    // damaging? If there are other ways around, placing a house there is no
    // issue. If not possible, keep within 10 blocks".
    //  - Two pieces whose footprints meet must lie STACK_GAP or more blocks
    //    apart in height; otherwise the newcomer is refused...
    //  - ...unless it is a building and all it meets are streets that can go:
    //    not the first piece, not a bridge's street, not the piece it hangs
    //    from, and with them gone (and their end caps and small pieces) every
    //    other piece still joins the first piece or a bridge's street. Then
    //    the streets come out and the building goes in.
    // Small pieces (villagers, lamps, decor: HOUSE_MIN_AREA columns or less)
    // and pieces inside another's box (its own interior) are left out.
    // ---------------------------------------------------------------------

    /** Pieces whose footprints meet must be this many blocks apart in height. */
    static final int STACK_GAP = 10;

    /** What overlapCheck found: why the piece may not go (or null), and the streets to take out if it goes. */
    public record Overlap(String refuse, List<PoolElementStructurePiece> gone) {}

    private static boolean meetXZ(BoundingBox a, BoundingBox b) {
        return a.minX() <= b.maxX() && a.maxX() >= b.minX() && a.minZ() <= b.maxZ() && a.maxZ() >= b.minZ();
    }

    private static boolean small(BoundingBox b) {
        return b.getXSpan() * b.getZSpan() <= VillageBridges.HOUSE_MIN_AREA;
    }

    /** Blocks between a and b in height (0 or less: they share heights). */
    private static int heightGap(BoundingBox a, BoundingBox b) {
        return Math.max(a.minY() - b.maxY(), b.minY() - a.maxY()) - 1;
    }

    /**
     * May a piece with box b go in among `pieces` (vanilla's list, the first
     * piece first), hanging from `parent`? See the section comment.
     */
    public static Overlap overlapCheck(Village v, BoundingBox b, boolean street, List<?> pieces, PoolElementStructurePiece parent) {
        List<PoolElementStructurePiece> under = new ArrayList<>();
        if (small(b)) return new Overlap(null, under);
        for (BoundingBox bb : v.bridgeBoxes)
            if (meetXZ(bb, b) && heightGap(bb, b) < STACK_GAP) return new Overlap("a bridge is over or under it (less than " + STACK_GAP + " blocks between)", under);
        for (int i = 0; i < pieces.size(); i++) {
            if (!(pieces.get(i) instanceof PoolElementStructurePiece p)) continue;
            BoundingBox pb = p.getBoundingBox();
            if (small(pb) || !meetXZ(pb, b) || pb.isInside(b.minX(), b.minY(), b.minZ()) && pb.isInside(b.maxX(), b.maxY(), b.maxZ())) continue;
            if (heightGap(pb, b) >= STACK_GAP) continue;
            boolean canGo = !street && isStreet(p) && i != 0 && p != parent && !v.keep.contains(p);
            if (!canGo) return new Overlap((isStreet(p) ? "a street" : "a building") + " at " + pb.getCenter().getX() + " " + pb.getCenter().getZ()
                + " is on the same land, less than " + STACK_GAP + " blocks above or below", under);
            under.add(p);
        }
        if (under.isEmpty()) return new Overlap(null, under);
        // Would taking them out cut anything off?
        int n = pieces.size();
        List<PoolElementStructurePiece> ps = new ArrayList<>(n);
        for (Object o : pieces) ps.add((PoolElementStructurePiece) o);
        List<Set<Integer>> nb = joins(ps);
        boolean[] gone = new boolean[n];
        for (int i = 0; i < n; i++) if (under.contains(ps.get(i))) {
            gone[i] = true;
            for (int k : nb.get(i)) if (k != 0 && !v.keep.contains(ps.get(k)) && (isCap(ps.get(k)) || small(ps.get(k).getBoundingBox()) && !isStreet(ps.get(k)))) gone[k] = true;
        }
        boolean[] seen = new boolean[n];
        java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
        for (int i = 0; i < n; i++) if (!gone[i] && (i == 0 || v.keep.contains(ps.get(i)))) { seen[i] = true; q.add(i); }
        while (!q.isEmpty()) for (int k : nb.get(q.poll())) if (!gone[k] && !seen[k]) { seen[k] = true; q.add(k); }
        for (int i = 0; i < n; i++) if (!gone[i] && !seen[i] && !small(ps.get(i).getBoundingBox()))
            return new Overlap("a street under it is the only way to " + ps.get(i).getBoundingBox().getCenter().getX() + " "
                + ps.get(i).getBoundingBox().getCenter().getZ() + " (less than " + STACK_GAP + " blocks between)", new ArrayList<>());
        List<PoolElementStructurePiece> all = new ArrayList<>();
        for (int i = 0; i < n; i++) if (gone[i]) all.add(ps.get(i));
        return new Overlap(null, all);
    }

    /** For the recorder: a piece refused by overlapCheck. */
    public static void refusedStacked(Village v, BoundingBox b, boolean street, String why) {
        if (v.rec != null) v.rec.refused(b, street ? "street" : "building", why);
    }

    /** Takes out the pieces an allowed overlapCheck named (from vanilla's list, the village's records and the queue). */
    @SuppressWarnings("unchecked")
    public static void takeOut(Village v, Overlap o, List<?> pieces) {
        if (o.gone().isEmpty()) return;
        Set<PoolElementStructurePiece> g = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        g.addAll(o.gone());
        ((List<Object>) pieces).removeIf(g::contains);
        for (PoolElementStructurePiece p : o.gone()) {
            BoundingBox pb = p.getBoundingBox();
            v.placed.removeIf(x -> x.equals(pb));
            v.streetBoxes.removeIf(x -> x.equals(pb));
            v.queued.remove(p);
            v.removed.add(p);
            if (v.rec != null) v.rec.pruned(pb, "removed: a building takes this street's land (the village has other ways round)");
        }
        for (Object o2 : pieces) ((PoolElementStructurePiece) o2).getJunctions().removeIf(j -> {
            for (PoolElementStructurePiece p : o.gone()) {
                BoundingBox b = p.getBoundingBox();
                if (j.getSourceX() >= b.minX() && j.getSourceX() <= b.maxX() && j.getSourceZ() >= b.minZ() && j.getSourceZ() <= b.maxZ()) return true;
            }
            return false;
        });
    }

    /** Which pieces join which: one's junction lies in the other's box (by columns). */
    private static List<Set<Integer>> joins(List<PoolElementStructurePiece> pieces) {
        int n = pieces.size();
        List<Set<Integer>> nb = new ArrayList<>();
        for (int i = 0; i < n; i++) nb.add(new HashSet<>());
        for (int i = 0; i < n; i++) for (JigsawJunction j : pieces.get(i).getJunctions()) {
            for (int k = 0; k < n; k++) {
                if (k == i) continue;
                BoundingBox b = pieces.get(k).getBoundingBox();
                if (j.getSourceX() >= b.minX() && j.getSourceX() <= b.maxX() && j.getSourceZ() >= b.minZ() && j.getSourceZ() <= b.maxZ()) {
                    nb.get(i).add(k);
                    nb.get(k).add(i);
                }
            }
        }
        return nb;
    }

    /** The village being laid out on this thread (start sets it, finish clears it). */
    private static final ThreadLocal<Village> CURRENT = new ThreadLocal<>();

    /** The layout is done (JigsawPlacementMixin, end of vanilla's addPieces): the thread's village is let go. */
    public static void finish(List<PoolElementStructurePiece> pieces) {
        Village v = CURRENT.get();
        CURRENT.remove();
        // A village with no home is not placed at all (WorldSettings.noEmptyVillages;
        // the user, 2026-11-28: "villages without any houses should not be placed at
        // all"): its pieces are cleared, and a structure with none is invalid, so the
        // game drops it (and StructureMixin its bridges). Homes: houses with no job
        // site (buildingKind); a village of only farms and workplaces counts as empty.
        if (v != null && v.model.settings.noEmptyVillages && v.homes == 0 && !pieces.isEmpty()) {
            if (System.getProperty("resonic.selfcheck") != null)
                dev.resonic.Resonic.LOGGER.info("Resonic: village at {} {} dropped: no homes ({} pieces)",
                    pieces.get(0).getBoundingBox().getCenter().getX(), pieces.get(0).getBoundingBox().getCenter().getZ(), pieces.size());
            pieces.clear();
            return;
        }
        if (v != null && System.getProperty("resonic.selfcheck") != null)
            dev.resonic.Resonic.LOGGER.info("Resonic: village layout: {} dead-end streets pruned while it grew ({} pieces left)", v.prunedStreets, pieces.size());
    }

    // ---------------------------------------------------------------------
    // Dead-end pruning, while the village grows (the user, 2026-11-27: "if a
    // piece has been a dead end or useless for the last 30 pieces placed,
    // remove it, and only let streets that fit buildings be placed there in
    // the future so it doesn't get insta filled back / also ... watch out not
    // to leave a bridge without any connection").
    //
    // Before, dead ends were all taken out once the layout was done (finish):
    // the land they held was lost to the village while it grew, and every
    // street's tip went, however new. Now:
    //  - Pieces are joined where one's junction (the point vanilla notes at
    //    each joint) lies in the other's box.
    //  - A street (not an end cap) is of no use if it lies on a branch that
    //    leads to no building: peeling off, again and again, streets with no
    //    building (rigid piece over HOUSE_MIN_AREA columns) on them and at
    //    most one other street, reaches it. A whole dead branch is of no use
    //    at once, from its tip back to where it leaves the useful streets.
    //    A street still waiting for its turn in line is never of no use yet.
    //  - Each such street notes the count of pieces placed when it became of
    //    no use (Village.deadSince); once DEAD_FOR more pieces are placed and
    //    it still is, it goes, with its end caps and small pieces (lamps,
    //    decor). Only tips go: a branch goes back from its tip, so a street
    //    whose newer tip is not yet due waits for it (the branch goes when its
    //    newest street has been of no use for DEAD_FOR pieces).
    //  - Its land is given back (vanilla's free space, by the mixin), so a
    //    building may use it. A street laid there later is on probation: once
    //    its own turn is over (all its ways out tried), if it is still of no
    //    use it goes at once, no DEAD_FOR wait. So only streets that get a
    //    building (or lead to one) stay on pruned land, and a pruned branch
    //    does not just grow back.
    //    Rejected: refusing new streets on pruned land outright (a street
    //    there that would carry houses is just what the land should get), and
    //    guessing, as a street is placed, whether a building would fit by it
    //    (the house slots are tried in its own turn, later).
    //  - Never taken: the first piece; the streets at each end of a bridge
    //    (Village.keep); and any street within BRIDGE_GRIP blocks of a bridge
    //    (the last of the copies laid on to the river, a street a bridge
    //    joins): a bridge always has a street at each end. These count as
    //    streets, not buildings: a dead end hanging off them still goes, but
    //    the streets between them and the village are a through way, so they
    //    stay (the user: "watch out not to leave a bridge without any
    //    connection"). The first piece counts as a street too (a branch off
    //    the town centre that leads nowhere goes).
    //  - Junctions into removed pieces are dropped, so the ground is not
    //    shaped for them.
    // When the layout stops, streets laid in its last DEAD_FOR pieces stay as
    // they are (capped). Rejected: a final pass taking every dead end out (as
    // before; the user, of it: "this doesn't make sense").
    // ---------------------------------------------------------------------

    static final int DEAD_FOR = 30;
    static final int BRIDGE_GRIP = 2;

    /** Land streets were pruned from (box) and the piece count then. */
    record PrunedLand(BoundingBox box, int at) {}

    /** Is street p on land pruned before it was placed (on probation)? */
    private static boolean onProbation(Village v, PoolElementStructurePiece p) {
        Integer born = v.born.get(p);
        if (born == null || !isStreet(p)) return false;
        for (PrunedLand l : v.prunedLand) if (l.at() <= born && meetXZ(l.box(), p.getBoundingBox())) return true;
        return false;
    }

    /** A piece's turn is over (mixin, end of tryPlacingChildren): a street on probation is judged now. */
    public static void turnOver(Village v, PoolElementStructurePiece p) {
        if (!v.queued.containsKey(p) && onProbation(v, p)) v.pruneDue = true;
    }

    /** The village's bridges' boxes (their space stays taken when pruned land is given back). */
    public static List<BoundingBox> bridgeBoxes(Village v) {
        return v.bridgeBoxes;
    }

    /** Should prune run before this turn? (Each new piece placed, or a probation street's turn over.) */
    public static boolean pruneNow(Village v) {
        return !v.capping && (v.count != v.prunedAt || v.pruneDue);
    }

    /**
     * Takes out the streets of no use for DEAD_FOR pieces (see the section
     * comment) from vanilla's list `raw` and the village's records; returns
     * their boxes, for the mixin to give their space back.
     */
    @SuppressWarnings("unchecked")
    public static List<BoundingBox> prune(Village v, List<?> raw) {
        v.prunedAt = v.count;
        v.pruneDue = false;
        int n = raw.size();
        List<PoolElementStructurePiece> ps = new ArrayList<>(n);
        for (Object o : raw) ps.add((PoolElementStructurePiece) o);
        for (PoolElementStructurePiece p : ps) v.born.putIfAbsent(p, v.count);
        List<Set<Integer>> nb = joins(ps);
        boolean[] anchor = new boolean[n];
        for (int i = 0; i < n; i++) {
            PoolElementStructurePiece p = ps.get(i);
            anchor[i] = i == 0 || v.keep.contains(p);
            if (!anchor[i] && isStreet(p)) for (BoundingBox bb : v.bridgeBoxes)
                if (meetXZ(bb.inflatedBy(BRIDGE_GRIP, 0, BRIDGE_GRIP), p.getBoundingBox())) { anchor[i] = true; break; }
        }
        // Which streets are of no use now (peeled with no wait), and since when.
        // A street still waiting in line (its house slots or ways out not yet
        // tried) is not: its clock starts once its turn is over. Counted from its
        // placing, as first written, a plains village fell from 38 buildings to
        // 22: in the cheapest-first order many streets wait more than DEAD_FOR
        // pieces for their turn, and went before their houses were tried.
        boolean[] useless = peel(ps, nb, anchor, i -> !v.queued.containsKey(ps.get(i)) && !v.allow.containsKey(ps.get(i)));
        for (int i = 0; i < n; i++) {
            PoolElementStructurePiece p = ps.get(i);
            if (useless[i]) v.deadSince.putIfAbsent(p, v.count);
            else v.deadSince.remove(p);
        }
        // Which go: peeled again, only tips that are due.
        boolean[] gone = peel(ps, nb, anchor, i -> {
            PoolElementStructurePiece p = ps.get(i);
            Integer since = v.deadSince.get(p);
            if (since == null) return false;
            if (v.count - since >= DEAD_FOR) return true;
            return onProbation(v, p) && !v.queued.containsKey(p) && !v.allow.containsKey(p);
        });
        List<BoundingBox> out = new ArrayList<>();
        int streets = 0;
        boolean[] peeled = gone.clone();                                       // the streets; their caps are added to gone below
        for (int i = 0; i < n; i++) if (peeled[i]) {
            PoolElementStructurePiece p = ps.get(i);
            streets++;
            if (v.rec != null) v.rec.pruned(p.getBoundingBox(), onProbation(v, p) && v.count - v.deadSince.get(p) < DEAD_FOR
                ? "removed: a street on pruned land that got no building"
                : "removed: dead-end street, of no use for the last " + (v.count - v.deadSince.get(p)) + " pieces placed");
            for (int k : nb.get(i)) {                                          // its end caps and small pieces go with it
                PoolElementStructurePiece q = ps.get(k);
                if (gone[k] || anchor[k] || !(isCap(q) || (!isStreet(q) && !isBuilding(q)))) continue;
                gone[k] = true;
                if (v.rec != null) v.rec.pruned(q.getBoundingBox(), "removed with it");
            }
        }
        if (streets == 0) return out;
        v.prunedStreets += streets;
        Set<PoolElementStructurePiece> g = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (int i = 0; i < n; i++) if (gone[i]) {
            PoolElementStructurePiece p = ps.get(i);
            BoundingBox pb = p.getBoundingBox();
            g.add(p);
            out.add(pb);
            v.placed.removeIf(x -> x.equals(pb));
            v.streetBoxes.removeIf(x -> x.equals(pb));
            v.buildings.removeIf(x -> x.equals(pb));
            v.queued.remove(p);
            v.deadSince.remove(p);
            v.removed.add(p);                                                  // if still in vanilla's queue, skipped (turn)
            if (isStreet(p)) v.prunedLand.add(new PrunedLand(pb, v.count));
        }
        ((List<Object>) raw).removeIf(g::contains);
        for (Object o : raw) ((PoolElementStructurePiece) o).getJunctions().removeIf(j -> {
            for (BoundingBox b : out) if (j.getSourceX() >= b.minX() && j.getSourceX() <= b.maxX() && j.getSourceZ() >= b.minZ() && j.getSourceZ() <= b.maxZ()) return true;
            return false;
        });
        return out;
    }

    /**
     * Peels dead-end streets off: again and again, a street (not an anchor,
     * not an end cap) with no building on it and at most one other street
     * (anchors and the first piece count as streets) goes, if `may` lets it.
     * Returns what went.
     */
    private static boolean[] peel(List<PoolElementStructurePiece> ps, List<Set<Integer>> nb, boolean[] anchor, java.util.function.IntPredicate may) {
        int n = ps.size();
        boolean[] gone = new boolean[n];
        for (boolean changed = true; changed; ) {
            changed = false;
            for (int i = 0; i < n; i++) {
                PoolElementStructurePiece p = ps.get(i);
                if (gone[i] || anchor[i] || !isStreet(p) || isCap(p)) continue;
                int streets = 0, buildings = 0;
                for (int k : nb.get(i)) {
                    if (gone[k]) continue;
                    PoolElementStructurePiece q = ps.get(k);
                    if (isBuilding(q) && k != 0) buildings++;
                    else if (k == 0 || isStreet(q) && !isCap(q)) streets++;
                }
                if (buildings > 0 || streets > 1 || !may.test(i)) continue;
                gone[i] = true;
                changed = true;
            }
        }
        return gone;
    }

    private static boolean isStreet(PoolElementStructurePiece p) {
        return p.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING;
    }

    private static boolean isCap(PoolElementStructurePiece p) {
        return p.getElement().toString().contains("terminator");
    }

    private static boolean isBuilding(PoolElementStructurePiece p) {
        BoundingBox b = p.getBoundingBox();
        return !isStreet(p) && b.getXSpan() * b.getZSpan() > VillageBridges.HOUSE_MIN_AREA;
    }

    /** A village round its first piece (start). */
    public static Village start(WorldModel model, PoolElementStructurePiece first, StructureTemplateManager templates) {
        Village v = new Village(model, first.getPosition().getX(), first.getPosition().getZ(), VillageBridges.woodFor(first.getElement().toString()));
        v.path = VillageBridges.pathFor(first.getElement().toString());
        v.templates = templates;
        CURRENT.set(v);
        mark(v, first.getBoundingBox());
        if (v.rec != null) v.rec.piece(first.getBoundingBox(), kindOf(first), first.getElement().toString());
        return v;
    }

    /** How far a town centre may be moved to stand clear of water (blocks), and the step between places tried. */
    static final int START_SHIFT = 32, START_STEP = 4;
    /** A way out with less than this much dry land straight ahead (blocks) has room for a street piece or two at most. */
    static final int START_MIN_RUN = 16;
    /** The land ahead of a way out that is weighed: this deep, this far to each side (blocks), sampled every 2. */
    static final int ROOM_DEPTH = 32, ROOM_HALF = 16;
    /** What moving the full START_SHIFT costs, in ways out's worth of room (0..1 each). */
    static final double SHIFT_COST = 0.5;

    public record StartPlace(BlockPos pos, Rotation rotation) {}

    /**
     * Where and how a village's first piece `e` goes (JigsawPlacementMixin),
     * near `pos`, where vanilla would put it turned `vanilla`; null to leave
     * it as vanilla has it.
     *
     * Every place within START_SHIFT (START_STEP apart) and every turn is
     * weighed; the best wins:
     *  - its box must stay clear of water (rule 1), else it is out;
     *  - each way out (outward street connector) scores the room ahead of it
     *    (exitRoom, 0..1): the dry share of the land ROOM_DEPTH ahead and
     *    ROOM_HALF to each side, cut back if the straight run ahead is short;
     *  - score = all ways out's room + the poorest one's again (so every way
     *    out facing open land beats one great and one blocked) - SHIFT_COST
     *    for moving the whole START_SHIFT (less for less) - one for every
     *    START_ROUGH blocks of height across its footprint (heightSpan) past
     *    the first START_ROUGH_FREE.
     * Vanilla's place and turn win ties: villages away from water are as in
     * vanilla. No dry place at all: vanilla's (rare; StructureMover already
     * chose the site away from water).
     *
     * Rejected, earlier versions the same day: only turning the piece (the
     * taiga meeting point was wet in all four turns); taking the nearest
     * place where ONE way out had a dry run ahead (the taiga meeting point's
     * two ways out are on adjacent sides; the nearest such place faced them
     * west and south, the south one onto a 4-block strip by the river, while
     * open land lay north and east: the user, "it already had open land to
     * the north east, it just never considered it"). Moving the site further
     * is StructureMover's job (a village moved far would leave its biome).
     */
    public static StartPlace startPlace(WorldModel model, StructurePoolElement e, StructureTemplateManager templates, BlockPos pos, Rotation vanilla,
                                        java.util.function.Predicate<BlockPos> biomeOk) {
        Rotation[] turns = {vanilla, Rotation.NONE, Rotation.CLOCKWISE_90, Rotation.CLOCKWISE_180, Rotation.COUNTERCLOCKWISE_90};
        BlockPos best = null;
        Rotation bestTurn = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int dz = -START_SHIFT; dz <= START_SHIFT; dz += START_STEP) for (int dx = -START_SHIFT; dx <= START_SHIFT; dx += START_STEP) {
            BlockPos p = pos.offset(dx, 0, dz);
            double shift = SHIFT_COST * Math.sqrt(dx * dx + dz * dz) / START_SHIFT;
            for (Rotation r : turns) {
                BoundingBox pb = e.getBoundingBox(templates, p, r);
                if (wetIn(model, pb.inflatedBy(NO_WATER, 0, NO_WATER)) || bySea(model, pb) != null) continue;
                // Vanilla checks the village's biome at its first piece's middle,
                // after this: moved where that fails, the whole village was
                // dropped (a plains village, once smoothness counted).
                if ((p != pos || r != vanilla) && !biomeOk.test(pb.getCenter())) continue;
                double s = startScore(model, e, templates, p, r) - shift
                    - Math.max(0, heightSpan(model, e.getBoundingBox(templates, p, r)) - START_ROUGH_FREE) / START_ROUGH;   // dug into a slope (the user, 2026-11-27)
                if (s > bestScore + 1e-9) { best = p; bestTurn = r; bestScore = s; }   // strict: earlier (vanilla's) wins ties
            }
        }
        if (best == null) {
            if (System.getProperty("resonic.selfcheck") != null)
                dev.resonic.Resonic.LOGGER.info("Resonic: village start at {} {}: no dry place within {} blocks, left as vanilla has it", pos.getX(), pos.getZ(), START_SHIFT);
            return null;
        }
        return chosen(pos, vanilla, best, bestTurn, String.format(java.util.Locale.ROOT, "face the most open land (score %.2f; ground under it spans %d blocks, vanilla's spot %d)",
            bestScore, heightSpan(model, e.getBoundingBox(templates, best, bestTurn)), heightSpan(model, e.getBoundingBox(templates, pos, vanilla))));
    }

    private static StartPlace chosen(BlockPos pos, Rotation vanilla, BlockPos p, Rotation r, String why) {
        if (p.equals(pos) && r == vanilla) return null;
        if (System.getProperty("resonic.selfcheck") != null)
            dev.resonic.Resonic.LOGGER.info("Resonic: village start at {} {} moved {} {} and turned {} -> {} to {}",
                pos.getX(), pos.getZ(), p.getX() - pos.getX(), p.getZ() - pos.getZ(), vanilla, r, why);
        return new StartPlace(p, r);
    }

    /** The room ahead of `e`'s ways out at p turned r: their rooms added up, plus the poorest one's again (see startPlace). */
    /**
     * Each this many blocks between the lowest and highest ground under a town
     * centre cost as much as a way out with no room (startPlace). The taiga
     * meeting point stood on a slope and was dug into it (the user,
     * 2026-11-27: "adjust it around a bit so it is somewhere smoother").
     */
    static final double START_ROUGH = 2;   // was 4 (with 4 free): the taiga centre still stood on 6 blocks of rise
    /**
     * ...past this many blocks only: a town centre on ground this smooth is
     * left where vanilla puts it (counting all of it moved a plains village
     * already on smooth enough ground; the user: "no need to be so hard on
     * it, only the taiga town center was an issue").
     */
    static final int START_ROUGH_FREE = 2;

    /** Blocks between the lowest and highest dry ground in box b (sampled every 2). */
    static int heightSpan(WorldModel model, BoundingBox b) {
        int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
        for (int z = b.minZ(); z <= b.maxZ(); z += 2) for (int x = b.minX(); x <= b.maxX(); x += 2) {
            int h = groundOrMin(model, x, z);
            if (h == Integer.MIN_VALUE) continue;
            lo = Math.min(lo, h);
            hi = Math.max(hi, h);
        }
        return hi < lo ? 0 : hi - lo;
    }

    private static double startScore(WorldModel model, StructurePoolElement e, StructureTemplateManager templates, BlockPos pos, Rotation r) {
        double sum = 0, poorest = 1;
        int exits = 0;
        BoundingBox box = e.getBoundingBox(templates, pos, r);
        for (StructureTemplate.JigsawBlockInfo j : e.getShuffledJigsawBlocks(templates, pos, r, RandomSource.create(0L))) {
            Direction f = JigsawBlock.getFrontFacing(j.info().state());
            if (f.getAxis().isVertical()) continue;
            // Streets only: a town centre's decor and villager connectors face
            // every way too, and counting them let a centre with its one street
            // facing a river score as well as one facing open land.
            if (!j.pool().identifier().getPath().contains("street")) continue;
            // Ways out only: a street connector whose front lies inside the
            // piece's own box leads across it, not to new land. (None found in
            // the taiga and savanna meeting points checked, 2026-11-27: their
            // street connectors all face out; kept as a guard for others.)
            if (box.isInside(j.info().pos().relative(f))) continue;
            double room = exitRoom(model, j.info().pos(), f);
            sum += room;
            poorest = Math.min(poorest, room);
            exits++;
        }
        return exits == 0 ? 0 : sum + poorest;
    }

    /**
     * Room ahead of a way out at `at` facing f, 0..1: the dry share of the
     * land ROOM_DEPTH ahead and ROOM_HALF to each side, times how much of
     * START_MIN_RUN the straight run ahead reaches (a street piece's width
     * clear of water, wetNear): open land behind a narrow dry neck is
     * worth little, the first street could not get there.
     */
    private static double exitRoom(WorldModel model, BlockPos at, Direction f) {
        int run = 0;
        BlockPos p = at;
        while (run < START_MIN_RUN) {
            p = p.relative(f);
            if (wetNear(model, p, f)) break;
            run++;
        }
        Direction side = f.getClockWise();
        int dry = 0, all = 0;
        for (int a = 2; a <= ROOM_DEPTH; a += 2) for (int s = -ROOM_HALF; s <= ROOM_HALF; s += 2) {
            BlockPos q = at.relative(f, a).relative(side, s);
            all++;
            if (!wet(model, q.getX(), q.getZ())) dry++;
        }
        return (double) dry / all * run / START_MIN_RUN;
    }

    /**
     * Half the width of land a town centre's first street needs (blocks):
     * street pieces' boxes are far wider than their path (taiga ones up to 16
     * across, with their side turns), and the whole box must stay dry.
     * A 3-wide line was tried first: dry, yet every street the taiga meeting
     * point tried was refused.
     */
    static final int START_HALF_WIDTH = 8;

    /** Water within NO_WATER of a street piece's width across p (facing f). */
    private static boolean wetNear(WorldModel model, BlockPos p, Direction f) {
        Direction side = f.getClockWise();
        for (int d = -START_HALF_WIDTH - NO_WATER; d <= START_HALF_WIDTH + NO_WATER; d++) {
            BlockPos q = p.relative(side, d);
            if (wet(model, q.getX(), q.getZ())) return true;
        }
        return false;
    }

    static String kindOf(PoolElementStructurePiece p) {
        return p.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING ? "street" : "building";
    }

    /**
     * Would a street with box b climb 2 blocks or more from one column to the next
     * anywhere along its way (WorldSettings.noSteepStreets; the user, 2026-11-28:
     * "avoid placing paths if the slope of it at any point is 2 vertical blocks per
     * 1 horizontal")? The ground (the terrain model's) along the box's long middle
     * line and the lines either side of it, where the path runs: a street's box is
     * wider than its path (16 in a taiga village), and the hillside beside a path
     * does not matter. Rejected: the whole box (it refused streets beside any bank).
     */
    static final int STEEP_STREET = 2;

    static boolean tooSteepForStreet(WorldModel model, BoundingBox b) {
        boolean alongX = b.getXSpan() >= b.getZSpan();
        int mid = alongX ? (b.minZ() + b.maxZ()) / 2 : (b.minX() + b.maxX()) / 2;
        int lo = alongX ? b.minX() : b.minZ(), hi = alongX ? b.maxX() : b.maxZ();
        int across0 = alongX ? b.minZ() : b.minX(), across1 = alongX ? b.maxZ() : b.maxX();
        for (int line = Math.max(across0, mid - 1); line <= Math.min(across1, mid + 1); line++) {
            int prev = Integer.MIN_VALUE;
            for (int s = lo; s <= hi; s++) {
                int x = alongX ? s : line, z = alongX ? line : s;
                ColumnPatch p = model.chunk(x >> 4, z >> 4);
                int i = p.index(x, z);
                if (p.hasWater(i)) { prev = Integer.MIN_VALUE; continue; }          // water is refused elsewhere
                int g = p.groundY[i];
                if (prev != Integer.MIN_VALUE && Math.abs(g - prev) >= STEEP_STREET) return true;
                prev = g;
            }
        }
        return false;
    }

    /** Rule 1: false if a piece with box b may not go there; records it when it may. */
    public static boolean allowed(Village v, BoundingBox b, boolean street, String what) {
        if (wetIn(v.model, b.inflatedBy(NO_WATER, 0, NO_WATER))) {
            if (v.rec != null) v.rec.refused(b, street ? "street" : "building", "water within " + NO_WATER + " blocks");
            return false;
        }
        String sea = bySea(v.model, b);
        if (sea != null) {
            if (v.rec != null) v.rec.refused(b, street ? "street" : "building", sea);
            return false;
        }
        if (street && v.model.settings.noSteepStreets && tooSteepForStreet(v.model, b)) {
            if (v.rec != null) v.rec.refused(b, "street", "too steep: the ground climbs 2 blocks or more in one");
            return false;
        }
        // Homes and workplaces are counted for preferKind.
        int kind = street ? 0 : buildingKind(what);
        mark(v, b);
        v.count++;
        if (!street) v.buildings.add(b);
        else v.streetBoxes.add(b);
        if (!street && b.getXSpan() * b.getZSpan() > VillageBridges.HOUSE_MIN_AREA) v.houses++;
        if (kind > 0) v.homes++;
        if (kind < 0) v.works++;
        if (!street && what.toLowerCase(java.util.Locale.ROOT).contains("farm")) v.farms++;
        if (v.rec != null) v.rec.piece(b, street ? "street" : "building", what);
        return true;
    }

    /**
     * Homes and workplaces by turns (the user, 2026-11-27: "try alternating
     * between houses and workstations, a village may look weird if it only
     * has houses or if it only has workstations"): a house slot's pieces are
     * tried with the kind the village has fewer of first (homes on a tie),
     * then the rest in vanilla's order, so the slot still gets whatever fits.
     * Farms, pens, stables and decor count as neither and keep their place.
     * Rejected: refusing a building whose kind was already ahead (tried
     * first): where workplaces rarely fit, as in a taiga village on hills,
     * every home was refused too, and the village got 7 buildings.
     */
    public static List<StructurePoolElement> preferKind(Village v, List<StructurePoolElement> pieces) {
        int want = v.homes <= v.works ? 1 : -1;
        List<StructurePoolElement> first = new ArrayList<>(), rest = new ArrayList<>();
        for (StructurePoolElement e : pieces) (buildingKind(e.toString()) == want ? first : rest).add(e);
        first.addAll(rest);
        return first;
    }

    /** Words in a village building's name that make it a workplace (a villager's job site). */
    // Farms are neither: how often they come is set by farmChance alone (houseOrder).
    // ("farm" was a workplace for a while, to get farms tried at all: as
    // "neither" they came after every home and workplace in preferKind's order.)
    private static final String[] WORK = {"armorer", "butcher", "cartographer", "fisher", "fletcher", "library", "mason",
        "shepherd", "tannery", "temple", "smith", "weaponsmith", "toolsmith"};

    /**
     * How much likelier each kind of building is drawn than vanilla's weight
     * says (the user, 2026-11-27: "libraries should be less common"). Matched
     * on the element's name; first match counts.
     * Only the plains' small library (the user, 2026-11-28: "I meant specifically
     * for plains libraries number 2 to be rarer, not in any other biome or the big
     * plains library, those are rare ... half the current chance"): every other
     * library keeps vanilla's weight.
     */
    private static final String[] REWEIGH = {"/plains_library_2",
        "/plains_stable_", "/plains_shepherds_house_", "/desert_tool_smith_", "/desert_large_farm_",
        "/savanna_shepherd_", "/savanna_tool_smith_", "/snowy_shepherds_house_",
        "/desert_fletcher_house_", "/plains_butcher_shop_", "/snowy_library_", "/taiga_animal_pen_",
        "/plains_library_1"};
    // All libraries 0.3, then 0.5 ("libraries can be only 50% rare instead 70%"), then 0.4 ("lets send
    // libraries to 0.4, now they are too common again"), then 0.3 again (the user, 2026-11-27); then
    // plains_library_2 alone, at half that, 0.15 (the user, 2026-11-28).
    // Every building in at least about 5 % of its kind's villages (the user, 2026-12-07: "all vilage
    // structures should have at least a 5% chance of appearing ... remove the % from other ones"):
    // those under it in borderstats (2600 blocks, 100 samples) drawn that much likelier, about
    // 5 / their share, rounded up (plains stable 1.4 %, shepherd 1.1 %; desert tool smith and large
    // farm 2.4 %; savanna shepherd 2.3 %, tool smith 4.7 %; snowy shepherd 0 %, never seen). Most
    // are big and often find no room, so being tried first more often is what helps; the others' draws
    // shrink by as much (the weights are relative).
    // Second round (the user, the same day, from a 100-sample run: "some are still under 5%, also,
    // there are too many small plain libraries"; "cut only the small library"): plains_library_2
    // 0.15 -> 0.05; desert tool smith 3 -> 5 and fletcher (2 %) x3; plains butcher (4 %) x2; snowy
    // library (5 %) and taiga animal pen (5 %) x1.5. Desert large farm: 0 of 41, vanilla 7 %; it is
    // already nearly always a farm slot's first try, so it is room it lacks. Snowy shepherds house:
    // 0 % in vanilla too (0 of 52 snowy villages), its weight cannot bring it.
    private static final double[] REWEIGHT = {0.2,
        5, 6, 5, 3,
        3, 1.6, 6,
        3, 2, 1.5, 1.5,
        8};
    // Fourth round (the user, the same day: "I still want the small library to be like 15% to 45%
    // chance, with the big one being like, 3 times rarer but still higher than 5%"): the small one in a
    // slot's list 1 time in 5 (always in it, it came to 1.63 per village; a fifth of that, about 0.33,
    // puts one in about 28 % of villages), the big one x8 (x1: 1.4 % of villages, limited by room;
    // tried first about 8 times as often, about 10 %).
    // Third round (the user, 2026-12-07: "library big has only 1% chance while library small has too
    // much"): a weight under 1 is now a chance of being tried at all (reweigh), and the big plains
    // library (11 x 17, 3 of 214 villages; it rarely finds room) x3.

    /**
     * Farms keep to the edge (the user, 2026-11-27: "make farms have 0%
     * likelihood of being placed right beside the village center and 90% at
     * 100 meters from it", then "I meant 90% of buildings are farms"): the
     * share of house slots that are farms, rising evenly with the slot's
     * street's distance from the town centre (straight line, blocks) from 0
     * at the centre to FARM_FAR_SHARE at FARM_FAR blocks, and no higher
     * beyond. Rolled once per slot (houseOrder): a farm slot tries its farms
     * first (the rest after, if none fits); any other slot has no farms in its
     * list. Rejected: walking distance (footFromCentre), as the user said
     * blocks from the centre; and a chance that farms were let into the slot's
     * list at all (as first read: few slots then drew a farm from the list).
     */
    // FARM_NEAR added (the user, 2026-11-27: "0 to 25 blocks to a target share of 0% only rising
    // after"): the share is 0 out to FARM_NEAR, then rises evenly to FARM_FAR_SHARE at FARM_FAR.
    static final double FARM_NEAR = 25, FARM_FAR = 100, FARM_FAR_SHARE = 0.9;

    /**
     * Job sites (workplaces and farms) may outnumber homes by at most this
     * (the user, 2026-11-27, of a spruce village with 1 house and several
     * farms and masonries: "we cant add so many work stations without
     * houses"). At the cap a slot's list holds no job sites: it takes a home,
     * or something that is neither (a pen, decor), or stays bare. Homes are
     * never held back. Rejected (earlier the same day): refusing any building
     * whose kind was ahead, homes too, which left a hilly taiga village with 7
     * buildings; here only job sites wait for homes.
     */
    static final int JOB_LEAD = 1;

    public static double farmChance(Village v, PoolElementStructurePiece street) {
        if (v.placed.isEmpty()) return 0;
        BlockPos c = v.placed.get(0).getCenter(), p = street.getBoundingBox().getCenter();
        double d = Math.hypot(p.getX() - c.getX(), p.getZ() - c.getZ());
        return Math.max(0, Math.min(FARM_FAR_SHARE, FARM_FAR_SHARE * (d - FARM_NEAR) / (FARM_FAR - FARM_NEAR)));
    }

    private static boolean isFarm(StructurePoolElement e) {
        return e.toString().toLowerCase(java.util.Locale.ROOT).contains("farm");
    }

    /**
     * The order a house slot on `street` tries its pieces in (the empty
     * element already out): a farm slot (farmChance) its farms first, then the
     * rest; any other slot the rest only. The rest in a weighted shuffle
     * (reweigh) then homes and workplaces by turns (preferKind).
     */
    public static List<StructurePoolElement> houseOrder(Village v, List<StructurePoolElement> pieces, RandomSource random, PoolElementStructurePiece street) {
        boolean farm = random.nextDouble() < farmChance(v, street);
        boolean jobsFull = v.works + v.farms >= v.homes + JOB_LEAD;          // job sites wait for homes (JOB_LEAD)
        List<StructurePoolElement> farms = new ArrayList<>(), rest = new ArrayList<>();
        for (StructurePoolElement e : pieces) {
            if (jobsFull && (isFarm(e) || buildingKind(e.toString()) < 0)) continue;
            (isFarm(e) ? farms : rest).add(e);
        }
        List<StructurePoolElement> out = new ArrayList<>();
        if (farm) out.addAll(reweigh(farms, random));
        out.addAll(preferKind(v, reweigh(rest, random)));
        return out;
    }

    /**
     * A house slot's pieces in a fresh weighted order, with REWEIGHT applied:
     * vanilla's shuffled list holds each piece once per weight point; here each
     * distinct piece gets a key u^(1/weight) (u uniform) and they go by key,
     * highest first (a weighted shuffle; Efraimidis and Spirakis). Each piece
     * is then in the list once: a slot tries every piece at most once, as
     * vanilla's own try loop skips nothing else.
     * Rejected: just repeating farms and dropping library copies in vanilla's
     * list (the first copy is all that counts, and a piece with weight 1 has
     * no copies to drop).
     */
    static List<StructurePoolElement> reweigh(List<StructurePoolElement> pieces, RandomSource random) {
        java.util.LinkedHashMap<StructurePoolElement, Integer> w = new java.util.LinkedHashMap<>();
        for (StructurePoolElement e : pieces) w.merge(e, 1, Integer::sum);
        List<Map.Entry<StructurePoolElement, Double>> keyed = new ArrayList<>();
        for (Map.Entry<StructurePoolElement, Integer> en : w.entrySet()) {
            double weight = en.getValue();
            String n = en.getKey().toString().toLowerCase(java.util.Locale.ROOT);
            double times = 1;
            for (int i = 0; i < REWEIGH.length; i++) if (n.contains(REWEIGH[i])) { times = REWEIGHT[i]; break; }
            // Made rarer (under 1): in this slot's list only that share of the time. Coming later in
            // the order was not enough: a slot tries down its whole list until something fits, so a
            // small building that fits nearly anywhere was taken whenever the bigger ones failed (the
            // user, 2026-12-07: the small plains library in 168 of 214 plains villages at 0.05).
            if (times < 1) {
                if (random.nextDouble() >= times) continue;
            } else weight *= times;
            keyed.add(Map.entry(en.getKey(), Math.pow(random.nextDouble(), 1.0 / weight)));
        }
        keyed.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        List<StructurePoolElement> out = new ArrayList<>(keyed.size());
        for (Map.Entry<StructurePoolElement, Double> en : keyed) out.add(en.getKey());
        return out;
    }

    /** +1 a home (a house with no job site), -1 a workplace, 0 anything else (farms, pens, stables, decor). */
    static int buildingKind(String element) {
        String n = element.toLowerCase(java.util.Locale.ROOT);
        int i = n.indexOf("village/");
        if (i < 0) return 0;
        n = n.substring(i);
        for (String w : WORK) if (n.contains(w)) return -1;
        // "house" in the piece's own name: every piece of the pool has "/houses/"
        // in its path, so checking the whole path (as first written) counted
        // accessories, pens, stables and farms as homes, and the JOB_LEAD cap and
        // preferKind saw far more homes than there were (a plains village: 18
        // counted, 7 built).
        String file = n.substring(n.lastIndexOf('/') + 1);
        return n.contains("/houses/") && file.contains("house") ? 1 : 0;
    }

    /** Vanilla found no room for a piece with box b (for the recorder: buildings only, why the slot stayed bare). */
    public static void noFit(Village v, BoundingBox b, boolean street) {
        if (v.rec == null || street) return;
        BoundingBox hit = null;
        for (BoundingBox pb : v.placed) if (pb.intersects(b)) { hit = pb; break; }
        v.rec.refused(b, "building", hit != null ? "no room: a piece of the village is in the way at " + hit.getCenter().getX() + " " + hit.getCenter().getZ()
            : "no room: past the village's reach");
    }

    /** The village now stands on the sides under box b. */
    private static void mark(Village v, BoundingBox b) {
        v.placed.add(b);
        for (int z = b.minZ(); z <= b.maxZ(); z += 2) for (int x = b.minX(); x <= b.maxX(); x += 2) {
            int s = v.sides.at(x, z);
            if (s >= 0) v.reached.add(s);
        }
    }

    /** What tryBridges laid: the street on to the river (copies of the one that reached it), the bridge, the street on the far bank. */
    public record Crossing(List<PoolElementStructurePiece> approach, VillageBridgePiece bridge, PoolElementStructurePiece far) {}

    /** Blocks from a to b along f. */
    private static int distance(BlockPos a, BlockPos b, Direction f) {
        return f.getAxis() == Direction.Axis.X ? (b.getX() - a.getX()) * f.getStepX() : (b.getZ() - a.getZ()) * f.getStepZ();
    }

    /**
     * Rule 3 for one street piece, after vanilla tried its connectors: for each
     * open connector, a river ahead, or to the left or right (the street then
     * turns toward it: the user, 2026-11-27, "turn toward it", after streets
     * ending in a corner or a dead end beside a river never got a bridge),
     * the checks, and if they pass the street on to the river, the bridge and
     * the street on the far bank. `fits` tells if a box is free in the village
     * (vanilla's own test); the caller marks used space and goes on from the
     * far street.
     */
    public static List<Crossing> tryBridges(Village v, PoolElementStructurePiece piece, StructureTemplateManager templates,
                                            LiquidSettings liquid, java.util.function.Predicate<BoundingBox> fits) {
        List<Crossing> out = new ArrayList<>();
        if (piece.getElement().getProjection() != StructureTemplatePool.Projection.TERRAIN_MATCHING) return out;
        // A straight street of this village, for laying streets on: this one if straight, else one laid before.
        // The smallest seen (by its box): it fits on narrower land past a river.
        if (straightWay(piece.getElement(), templates, piece.getRotation()) != null) {
            BoundingBox nb = piece.getElement().getBoundingBox(templates, BlockPos.ZERO, Rotation.NONE);
            if (v.straight == null || nb.getXSpan() * nb.getZSpan() < v.straightArea) {
                v.straight = piece.getElement();
                v.straightArea = nb.getXSpan() * nb.getZSpan();
            }
        }
        List<StructureTemplate.JigsawBlockInfo> js = piece.getElement().getShuffledJigsawBlocks(templates, piece.getPosition(), piece.getRotation(), RandomSource.create(0L));
        for (StructureTemplate.JigsawBlockInfo j : js) {
            Direction f = JigsawBlock.getFrontFacing(j.info().state());
            if (f.getAxis().isVertical()) continue;
            BlockPos at = j.info().pos(), front = at.relative(f);
            if (closed(piece, front)) continue;                                // something hangs there
            Allow al = v.allow.get(piece);
            if (al != null && !al.lets(j)) continue;                            // not this call's way out (it waits its own turn)
            for (Direction g : new Direction[] {f, f.getClockWise(), f.getCounterClockWise()}) {
                // A turned path, 3 wide, starts a block further out: started at
                // `front`, its side lay on the street's last block (inside the
                // street's box: "a piece of the village is in the way").
                Crossing c = attempt(v, piece, at, g == f ? front : front.relative(f), f, g, templates, liquid, fits);
                if (c == null) continue;
                piece.addJunction(new JigsawJunction(front.getX(), at.getY(), front.getZ(), 0, StructureTemplatePool.Projection.TERRAIN_MATCHING));
                out.add(c);
                break;
            }
        }
        // More tries (the user, 2026-11-27: "increase the attempts at building a
        // bridge"): from the middle of each side of the street, straight out,
        // once per street (its first turn), where nothing of the village stands
        // just outside. A path may leave a street from its side.
        // Straight streets only: their box is their road, so the middle of a
        // side is the road's edge. A corner's or crossing's box also holds land
        // beside its road, where a house may stand (the user, 2026-11-27: a
        // bridge path leaving turn_01's box from the middle of its east side,
        // "the backside of a house ... there are no paths there"). And the
        // blocks just inside the side (SIDE_IN) must hold no building either.
        Allow al = v.allow.get(piece);
        if (out.isEmpty() && !isCap(piece) && (al == null || al.others())
            && straightWay(piece.getElement(), templates, piece.getRotation()) != null) {
            BoundingBox b = piece.getBoundingBox();
            int y = piece.getPosition().getY(), mx = (b.minX() + b.maxX()) / 2, mz = (b.minZ() + b.maxZ()) / 2;
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos at = switch (d) {
                    case NORTH -> new BlockPos(mx, y, b.minZ());
                    case SOUTH -> new BlockPos(mx, y, b.maxZ());
                    case WEST -> new BlockPos(b.minX(), y, mz);
                    default -> new BlockPos(b.maxX(), y, mz);
                };
                BlockPos front = at.relative(d);
                if (taken(v, front) || buildingIn(v, at, d.getOpposite(), SIDE_IN)) continue;
                Crossing c = attempt(v, piece, at, front, d, d, templates, liquid, fits);
                if (c == null) continue;
                piece.addJunction(new JigsawJunction(front.getX(), at.getY(), front.getZ(), 0, StructureTemplatePool.Projection.TERRAIN_MATCHING));
                out.add(c);
                break;
            }
        }
        return out;
    }

    /**
     * The way to lay a straight street toward g: the turn of `e` whose two
     * connectors face g and back on one line, {turn index, back connector x,
     * z (at position 0), length (blocks between them, both counted)}; null if
     * `e` is not straight. Rotation `prefer` is tried first.
     */
    static int[] straightWay(StructurePoolElement e, StructureTemplateManager templates, Rotation prefer) {
        for (Direction g : Direction.Plane.HORIZONTAL) {
            int[] w = straightWay(e, templates, g, prefer);
            if (w != null) return w;
        }
        return null;
    }

    static int[] straightWay(StructurePoolElement e, StructureTemplateManager templates, Direction g, Rotation prefer) {
        Rotation[] order = {prefer, Rotation.NONE, Rotation.CLOCKWISE_90, Rotation.CLOCKWISE_180, Rotation.COUNTERCLOCKWISE_90};
        for (Rotation r : order) {
            List<StructureTemplate.JigsawBlockInfo> js = e.getShuffledJigsawBlocks(templates, BlockPos.ZERO, r, RandomSource.create(0L));
            for (StructureTemplate.JigsawBlockInfo a : js) {
                if (JigsawBlock.getFrontFacing(a.info().state()) != g.getOpposite()) continue;   // the back, facing away from g
                BlockPos pa = a.info().pos();
                for (StructureTemplate.JigsawBlockInfo b : js) {
                    if (JigsawBlock.getFrontFacing(b.info().state()) != g) continue;
                    BlockPos pb = b.info().pos();
                    boolean line = g.getAxis() == Direction.Axis.X ? pa.getZ() == pb.getZ() : pa.getX() == pb.getX();
                    int len = g.getAxis() == Direction.Axis.X ? (pb.getX() - pa.getX()) * g.getStepX() : (pb.getZ() - pa.getZ()) * g.getStepZ();
                    if (line && len > 0) return new int[] {r.ordinal(), pa.getX(), pa.getZ(), len + 1};
                }
            }
        }
        return null;
    }

    /**
     * One try at a river from the open end `at` of a street (front: the column
     * past it), going way g (ahead or turned). Null if there is no river that
     * way within LOOK_AHEAD, or a check fails (noted for the recorder).
     */
    private static Crossing attempt(Village v, PoolElementStructurePiece piece, BlockPos at, BlockPos front, Direction f, Direction g,
                                    StructureTemplateManager templates, LiquidSettings liquid, java.util.function.Predicate<BoundingBox> fits) {
        // Water that way? (A street piece is long, 16 blocks and more: refused
        // by rule 1, a street stops well before the water.) For a turn the
        // street starts at `front` and goes on along g.
        int first = -1;
        for (int d = 1; d <= LOOK_AHEAD; d++) if (wetAcross(v.model, front.relative(g, d), g)) { first = d; break; }
        if (first < 0) return null;                                            // no river that way
        int last = first;
        // New worlds (WorldSettings.newBridges) bridge water up to NEW_BRIDGE_MAX_WATER blocks wide.
        int maxSpan = v.model.settings.newBridges ? NEW_BRIDGE_MAX_WATER - 1 : BRIDGE_MAX_WATER;
        while (last - first < maxSpan && wetAcross(v.model, front.relative(g, last + 1), g)) last++;
        BlockPos water = front.relative(g, first);
        BlockPos landing = front.relative(g, last + 1 + NO_WATER);             // the far street starts here
        if (wetAcross(v.model, front.relative(g, last + 1), g)) { note(v, at, front.relative(g, last + 1), "too wide"); return null; }
        int side = v.sides.at(landing.getX(), landing.getZ());
        // The checks the user asked for.
        if (v.bridges >= v.maxBridges()) {
            note(v, at, landing, "no bridge left (" + v.bridges + " of " + v.maxBridges() + ": 1 + one per 10 buildings, the village has " + v.houses + ")");
            return null;
        }
        if (side < 0) { note(v, at, landing, "no land past it"); return null; }
        Worth worth = bridgeWorth(v, at, landing);
        if (worth.refuse() != null) { if (v.rec != null) v.rec.noBridge(at, landing, "river reached, no bridge: " + worth.refuse(), worth); return null; }
        // The street laid toward the river: this one if it is straight that
        // way, else the village's straight street turned that way.
        StructurePoolElement e = v.straight != null ? v.straight : piece.getElement();
        int[] way = straightWay(e, templates, g, piece.getRotation());
        if (way == null && e != piece.getElement()) {
            e = piece.getElement();
            way = straightWay(e, templates, g, piece.getRotation());
        }
        if (way == null) { note(v, at, landing, "no straight street to lay"); return null; }
        Rotation rot = Rotation.values()[way[0]];
        int y = piece.getPosition().getY();
        // On to the river: a plain path, 3 wide, laid by the bridge piece over
        // the land up to the water's band, then the arch (VillageBridgePiece).
        // Straight on it starts at the street's end; turned, at the column past
        // it, the corner. (Copies of the village's street piece at first: its
        // box, wider than its path, met the band or the village's other pieces,
        // and no turn ever reached the water: "the street cannot reach the
        // river" 8 times in 8 at the seed 2026 taiga village.)
        List<PoolElementStructurePiece> approach = new ArrayList<>();
        BlockPos end = front;                                                  // the column past the street's end (outside its box)
        // The street on the far bank, the same way, its back connector at the
        // landing: moved on along g until its box (with the 2-block band) is on
        // dry ground and free; the path runs on to it. (Set right at the bank,
        // a street piece's box, wider and longer than its path, reached back
        // into the band: "no room for a street on the far bank" 8 times in 8.)
        // The arch spans the water and its bands, from `end` counted.
        int archStart = Math.max(0, first - NO_WATER - 1), archEnd = last + NO_WATER + 1;
        BlockPos farPos = null;
        BoundingBox farBox = null;
        VillageBridgePiece bridge = null;
        String why = "no room for a street on the far bank";
        // Of the places the far street fits, the one with the most open land
        // round it (landRoom), less LANDING_PATH_COST per block further: the
        // first that merely fit put a plains village's far street on the 8-block tip of a wedge
        // between two rivers, where every way on met water or its own pieces,
        // and the wide land 15 blocks further was never reached (the user,
        // 2026-11-27).
        double bestRoom = -1;
        BlockPos landingAt = null;
        BoundingBox joins = null;
        // How far past the bank the path may run before the far street starts: at most
        // FAR_PATH_MAX blocks from the water (WorldSettings.shortBridgePaths; the user,
        // 2026-11-28: "stop their path relatively after the river bank, like, dont go
        // further than 10 blocks"); the landing itself is NO_WATER + 1 past it.
        int maxMore = v.model.settings.shortBridgePaths ? FAR_PATH_MAX - (NO_WATER + 1) : LOOK_AHEAD;
        for (int more = 0; more <= maxMore; more++) {
            BlockPos land = landing.relative(g, more);
            if (wetAcross(v.model, land, g)) break;                            // more water: no further
            // A street of the village already there: the bridge joins it, no
            // new street needed. (A new far street was always laid at first:
            // once the village had built on the far bank, it never fit, and a
            // plains village with its two parts far apart on foot got no second
            // bridge, "a piece of the village is in the way" 27 times.)
            BoundingBox st = null;
            // (Within JOIN_REACH of a street: right on one, as first, almost never
            // happened; landings came down beside streets, among house lots.)
            for (BoundingBox sb : v.streetBoxes) if (sb.minX() - JOIN_REACH <= land.getX() && land.getX() <= sb.maxX() + JOIN_REACH
                && sb.minZ() - JOIN_REACH <= land.getZ() && land.getZ() <= sb.maxZ() + JOIN_REACH) { st = sb; break; }
            if (st != null) {
                VillageBridgePiece br = VillageBridgePiece.across(v.model, end, land, g, HALF_WIDTH, v.wood, v.path, archStart, archEnd, v.model.settings.newBridges);
                if (br == null) { why = "it would stand over high ground between the banks"; break; }   // BridgeLayout.overHighGround
                BoundingBox hit = null;
                for (BoundingBox pb : v.buildings) if (pb.intersects(br.getBoundingBox())) { hit = pb; break; }
                for (BoundingBox ob : v.bridgeBoxes) if (hit == null && ob.inflatedBy(1, 0, 1).intersects(br.getBoundingBox())) hit = ob;
                if (hit != null) { why = "a building or bridge is in the way at " + hit.getCenter().getX() + " " + hit.getCenter().getZ(); break; }
                joins = st;
                bridge = br;
                landingAt = land;
                break;
            }
            BlockPos fp = new BlockPos(land.getX() - way[1], y, land.getZ() - way[2]);
            BoundingBox fb = e.getBoundingBox(templates, fp, rot);
            if (wetIn(v.model, fb.inflatedBy(NO_WATER, 0, NO_WATER)) || bySea(v.model, fb) != null) continue;
            VillageBridgePiece br = VillageBridgePiece.across(v.model, end, land, g, HALF_WIDTH, v.wood, v.path, archStart, archEnd, v.model.settings.newBridges);
            if (br == null) { why = "it would stand over high ground between the banks"; break; }   // the arch is the same further on
            // The path and bridge may cross the village's streets (a junction),
            // never its buildings; the far street must fit the village's free
            // space, as any piece it grows from. (Every piece blocked them at
            // first: the path to the water crossed the village's own streets.)
            BoundingBox hit = null;
            for (BoundingBox pb : v.buildings) if (pb.intersects(br.getBoundingBox())) { hit = pb; break; }
            // Nor over or under another bridge (path included), with a block
            // between: a taiga village laid one across another's path (the
            // user, 2026-11-27: "building a bridge over another bridge").
            BoundingBox other = null;
            for (BoundingBox ob : v.bridgeBoxes) if (ob.inflatedBy(1, 0, 1).intersects(br.getBoundingBox())) { other = ob; break; }
            if (other != null) {
                why = "another bridge is in the way at " + other.getCenter().getX() + " " + other.getCenter().getZ();
                continue;
            }
            if (hit != null || !fits.test(fb)) {
                if (hit == null) for (BoundingBox pb : v.placed) if (pb.intersects(fb)) { hit = pb; break; }
                why = hit != null ? "a piece of the village is in the way at " + hit.getCenter().getX() + " " + hit.getCenter().getZ()
                                  : "past the village's reach (vanilla keeps a village within 80 blocks of its middle)";
                continue;
            }
            double room = landRoom(v.model, fb) - LANDING_PATH_COST * more;
            if (room > bestRoom + 1e-9) {
                bestRoom = room;
                farPos = fp;
                farBox = fb;
                bridge = br;
                landingAt = land;
            }
        }
        if (bridge == null) { note(v, at, landing, why); return null; }
        landing = landingAt;
        PoolElementStructurePiece far = null;
        if (joins == null) {
            far = new PoolElementStructurePiece(templates, e, farPos, piece.getGroundLevelDelta(), rot, farBox, liquid);
            BlockPos farFront = landing.relative(g.getOpposite());
            far.addJunction(new JigsawJunction(farFront.getX(), at.getY(), farFront.getZ(), 0, StructureTemplatePool.Projection.TERRAIN_MATCHING));
        }
        for (int k = 0; k < approach.size(); k++) {
            PoolElementStructurePiece a = approach.get(k);
            // Its back connector is taken (by the street behind); its front one
            // too, but for the last, whose front faces the bridge: taken as well.
            for (StructureTemplate.JigsawBlockInfo ji : e.getShuffledJigsawBlocks(templates, a.getPosition(), rot, RandomSource.create(0L))) {
                Direction h = JigsawBlock.getFrontFacing(ji.info().state());
                if (h.getAxis() != g.getAxis()) continue;
                BlockPos kf = ji.info().pos().relative(h);
                a.addJunction(new JigsawJunction(kf.getX(), at.getY(), kf.getZ(), 0, StructureTemplatePool.Projection.TERRAIN_MATCHING));
            }
            mark(v, a.getBoundingBox());
            if (v.rec != null) v.rec.piece(a.getBoundingBox(), "street", k == 0 && g != f ? "the street turns toward the river" : "the street goes on to the river");
        }
        v.bridges++;
        v.reached.add(side);
        v.links.add(new Link(v.sides.at(at.getX(), at.getZ()), side, end, landing, bridge.getBoundingBox()));
        v.bridgeBoxes.add(bridge.getBoundingBox());
        if (far != null) {
            mark(v, farBox);
            v.streetBoxes.add(farBox);
        }
        if (v.rec != null) {
            v.rec.piece(bridge.getBoundingBox(), "street", g != f ? "the street turns toward the river (path)" : "the street goes on to the river (path)");
            v.rec.bridge(bridge.archBox(), "bridge " + v.bridges + " of " + v.maxBridges() + ": " + worth.why()
                + (joins != null ? "; it joins the street at " + joins.getCenter().getX() + " " + joins.getCenter().getZ() : ""), worth);
            if (far != null) v.rec.piece(farBox, "street", "the street goes on past the bridge");
        }
        return new Crossing(approach, bridge, far);
    }

    /** A bridge's landing this close to one of the village's streets (blocks) joins it instead of laying a new street. */
    static final int JOIN_REACH = 2;

    /** A bridge laid: from side `from` (its near end `near`) to side `to` (its far end `far`). */
    record Link(int from, int to, BlockPos near, BlockPos far, BoundingBox box) {}

    /** The column of box b nearest p (p itself if inside). */
    private static BlockPos nearestIn(BoundingBox b, BlockPos p) {
        return new BlockPos(Math.max(b.minX(), Math.min(b.maxX(), p.getX())), p.getY(), Math.max(b.minZ(), Math.min(b.maxZ(), p.getZ())));
    }

    /**
     * Bridges by distance on foot (the user, 2026-11-27: "bridge logic
     * shouldn't check which regions are separate only ... For building a
     * bridge to spot X, get the building that is furthest away from it by foot
     * (being across the river = infinite distance) if building the bridge
     * decreases the distance from X to the new furthest building by 60
     * meters, do it"; then, the same day, any pair of buildings and X:
     * bridgeWorth). X is the far landing; the buildings are the village's
     * (rigid pieces over HOUSE_MIN_AREA columns, the town centre among them).
     * Distance on foot is simplified (as the user allowed): on one side of the
     * water, blocks along x plus along z between the two points (streets run
     * that way); across, only over bridges (shortest way, through any number
     * of them; walk). A side the village has not crossed to is infinitely far,
     * so the first bridge to a new side always saves enough.
     */
    // 60, then 100 ("raise the parameter ... to 100 meters saved"), then 60 on wasted distance (the
    // user, 2026-11-27: "distance on foot - distance on a straight line = wasted distance; if the wasted
    // distance dropped by 60 for any pair, make a bridge"). The straight line between a pair does not
    // change with a bridge, so the wasted distance drops by just what the walk drops by.
    static final int BRIDGE_SAVES = 150;   // then 100 again, then 150 (the user, 2026-11-27: "bridges need to save 150m")

    private static int walk(BlockPos a, BlockPos b) {
        return Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ());
    }

    /** Blocks on foot from a to b over the village's bridges `links` (Integer.MAX_VALUE: no way). */
    static int walk(Village v, BlockPos a, BlockPos b, List<Link> links) {
        return walk(v, a, b, links, null);
    }

    /**
     * The way walk takes from a to b, as the points it turns at: a, the bridge
     * ends it uses in order, b (empty: no way). For the recorder, which draws
     * a bridge's old way (the user, 2026-11-27: "show the old path when
     * building a bridge"). Between two points the walk is blocks along x then
     * along z, so the page draws each leg as an L.
     */
    static List<BlockPos> route(Village v, BlockPos a, BlockPos b, List<Link> links) {
        List<BlockPos> way = new ArrayList<>();
        walk(v, a, b, links, way);
        return way;
    }

    /** walk, and if `way` is given, the points it passes (route). */
    private static int walk(Village v, BlockPos a, BlockPos b, List<Link> links, List<BlockPos> way) {
        int n = 2 + 2 * links.size();
        int[] prev = new int[n];
        java.util.Arrays.fill(prev, -1);
        BlockPos[] p = new BlockPos[n];
        int[] side = new int[n];
        p[0] = a; p[1] = b;
        for (int k = 0; k < links.size(); k++) { p[2 + 2 * k] = links.get(k).near; p[3 + 2 * k] = links.get(k).far; }
        for (int k = 0; k < n; k++) side[k] = v.sides.at(p[k].getX(), p[k].getZ());
        long[] d = new long[n];
        boolean[] done = new boolean[n];
        java.util.Arrays.fill(d, Long.MAX_VALUE);
        d[0] = 0;
        for (int it = 0; it < n; it++) {
            int u = -1;
            for (int k = 0; k < n; k++) if (!done[k] && d[k] != Long.MAX_VALUE && (u < 0 || d[k] < d[u])) u = k;
            if (u < 0) break;
            done[u] = true;
            for (int k = 0; k < n; k++) {
                if (done[k]) continue;
                long w = -1;
                // Same side (or a point off the map of sides: let through), on foot;
                if (side[u] == side[k] || side[u] < 0 || side[k] < 0) w = walk(p[u], p[k]);
                // or over a bridge, its two ends.
                if (u >= 2 && k >= 2 && (u - 2) / 2 == (k - 2) / 2) w = walk(p[u], p[k]);
                if (w >= 0 && d[u] + w < d[k]) { d[k] = d[u] + w; prev[k] = u; }
            }
        }
        if (way != null && d[1] != Long.MAX_VALUE) {
            for (int k = 1; k >= 0; k = prev[k]) way.add(0, p[k]);
        }
        return d[1] == Long.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.min(Integer.MAX_VALUE - 1, d[1]);
    }

    /**
     * What bridgeWorth found: why not (or null), why yes, the landing x, and
     * for the recorder the pair of places whose walk the bridge shortens most
     * (a, b: building boxes, or the landing's column), with the walk before
     * and with the bridge (Integer.MAX_VALUE: no way on foot), and the way
     * that walk took before the bridge (route; empty when there was none).
     */
    public record Worth(String refuse, String why, BlockPos x, BoundingBox a, BoundingBox b, int before, int after, List<BlockPos> old) {}

    /**
     * A bridge from `at` to the landing `x` (the user, 2026-11-27: "when
     * making a bridge which goes to X, find for any pair of buildings, if
     * building the bridge would decrease the walking distance between them by
     * 60. also consider X as a building here, so that if X is on another side
     * of a river, it will tell u the distance from any building to X will
     * drop from infinite to something else"). Every pair among the village's
     * buildings (the town centre too) and X: the walk before and with the
     * bridge (walk); built if some pair's walk is BRIDGE_SAVES or more shorter
     * (no way to some way counts as any saving). Rejected (the same day):
     * only the walk from X to the building furthest from it.
     */
    private static Worth bridgeWorth(Village v, BlockPos at, BlockPos x) {
        List<BoundingBox> places = new ArrayList<>();
        if (!v.placed.isEmpty()) places.add(v.placed.get(0));                  // the town centre
        for (BoundingBox b : v.buildings) if (!small(b)) places.add(b);
        places.add(new BoundingBox(x.getX(), x.getY(), x.getZ(), x.getX(), x.getY(), x.getZ()));   // X, the landing
        List<Link> with = new ArrayList<>(v.links);
        with.add(new Link(v.sides.at(at.getX(), at.getZ()), v.sides.at(x.getX(), x.getZ()), at, x, null));
        long best = Long.MIN_VALUE;
        int bi = -1, bj = -1, b0 = 0, b1 = 0;
        for (int i = 0; i < places.size(); i++) for (int j = i + 1; j < places.size(); j++) {
            BlockPos p = places.get(i).getCenter(), q = places.get(j).getCenter();
            int d0 = walk(v, p, q, v.links), d1 = walk(v, p, q, with);
            long saved = d0 == Integer.MAX_VALUE ? (d1 == Integer.MAX_VALUE ? 0 : Long.MAX_VALUE) : (long) d0 - d1;
            if (saved > best) { best = saved; bi = i; bj = j; b0 = d0; b1 = d1; }
        }
        if (bi < 0) return new Worth("nothing to join yet", null, x, null, null, 0, 0, List.of());
        BoundingBox a = places.get(bi), b = places.get(bj);
        List<BlockPos> old = route(v, a.getCenter(), b.getCenter(), v.links);
        // Wasted distance: on foot less in a straight line.
        int line = (int) Math.round(Math.sqrt(a.getCenter().distSqr(b.getCenter())));
        String pair = name(a, x) + " and " + name(b, x),
            from = b0 == Integer.MAX_VALUE ? "no way on foot" : (b0 - line) + " blocks wasted (" + b0 + " on foot, " + line + " in a straight line)",
            to = b1 == Integer.MAX_VALUE ? "no way" : (b1 - line) + " wasted";
        if (best < BRIDGE_SAVES)
            return new Worth("it saves too little: the most it cuts the wasted distance of a walk is " + Math.max(0, best) + " blocks (" + pair + ": " + from + " to " + to
                + "; needs " + BRIDGE_SAVES + ")", null, x, a, b, b0, b1, old);
        return new Worth(null, "between " + pair + ": " + from + " goes to " + to, x, a, b, b0, b1, old);
    }

    /** A place in bridgeWorth's words: the landing, or a building's middle. */
    private static String name(BoundingBox b, BlockPos x) {
        return b.getXSpan() == 1 && b.getZSpan() == 1 && b.minX() == x.getX() && b.minZ() == x.getZ() ? "the far bank (X)"
            : "the building at " + b.getCenter().getX() + " " + b.getCenter().getZ();
    }

    /**
     * How far round a far-bank street open land is weighed (landRoom, blocks),
     * and what each block of path beyond the first place it fits costs (in
     * share of open land). Rejected: taking the first place with 75% open
     * land round it: the wedge's tip already passed, and nothing changed.
     */
    static final int LANDING_LOOK = 16;
    static final double LANDING_PATH_COST = 0.004;

    /** Dry share (0..1) of the land within LANDING_LOOK of box b, sampled every 2 blocks: room for the village to grow on from it. */
    static double landRoom(WorldModel model, BoundingBox b) {
        int dry = 0, all = 0;
        for (int z = b.minZ() - LANDING_LOOK; z <= b.maxZ() + LANDING_LOOK; z += 2)
            for (int x = b.minX() - LANDING_LOOK; x <= b.maxX() + LANDING_LOOK; x += 2) {
                all++;
                if (!wet(model, x, z)) dry++;
            }
        return all == 0 ? 0 : (double) dry / all;
    }

    private static void note(Village v, BlockPos at, BlockPos landing, String why) {
        if (v.rec != null) v.rec.noBridge(at, landing, why);
    }

    /** True if a junction of the piece sits at the column in front of a connector (something hangs there). */
    private static boolean closed(PoolElementStructurePiece p, BlockPos front) {
        for (JigsawJunction j : p.getJunctions()) if (j.getSourceX() == front.getX() && j.getSourceZ() == front.getZ()) return true;
        return false;
    }

    /** Inland water across a bridge's width at p (the line across direction f). */
    private static boolean wetAcross(WorldModel model, BlockPos p, Direction f) {
        Direction side = f.getClockWise();
        for (int d = -HALF_WIDTH; d <= HALF_WIDTH; d++) {
            BlockPos q = p.relative(side, d);
            if (wet(model, q.getX(), q.getZ())) return true;
        }
        return false;
    }

    static boolean wetIn(WorldModel model, BoundingBox b) {
        for (int z = b.minZ(); z <= b.maxZ(); z++) for (int x = b.minX(); x <= b.maxX(); x++) if (wet(model, x, z)) return true;
        return false;
    }

    /**
     * The sea keeps villages off (the user, 2026-11-28: "dont let villages
     * expand to beaches/oceans much like they can to rivers"). wet() counts
     * only inland water, so a village grew right over the shore and onto the
     * sand. A piece with box b may not stand
     *  - within SEA_MARGIN blocks of the sea, or
     *  - on the beach: with the sea within SEA_LOOK blocks, any of its ground
     *    within BEACH_RISE blocks of the sea's surface (beaches here are land
     *    within 2-3 blocks of sea level by the coast, WorldModel's climate).
     * Returns why not, or null. Columns are sampled every 2 blocks.
     * Rejected: treating the sea like a river (NO_WATER, 2 blocks), which still
     * left the whole beach to the village.
     */
    static String bySea(WorldModel model, BoundingBox b) {
        int seaY = Integer.MIN_VALUE, near = Integer.MAX_VALUE;
        for (int z = b.minZ() - SEA_LOOK; z <= b.maxZ() + SEA_LOOK; z += 2) for (int x = b.minX() - SEA_LOOK; x <= b.maxX() + SEA_LOOK; x += 2) {
            ColumnPatch p = model.chunk(x >> 4, z >> 4);
            int i = p.index(x, z);
            if (!p.hasWater(i) || (p.flags[i] & ColumnPatch.OCEAN) == 0) continue;
            int d = Math.max(Math.max(b.minX() - x, x - b.maxX()), Math.max(b.minZ() - z, z - b.maxZ()));
            near = Math.min(near, Math.max(0, d));
            seaY = Math.max(seaY, p.waterY[i]);
        }
        if (seaY == Integer.MIN_VALUE) return null;
        if (near <= SEA_MARGIN) return "the sea within " + SEA_MARGIN + " blocks";
        for (int z = b.minZ(); z <= b.maxZ(); z += 2) for (int x = b.minX(); x <= b.maxX(); x += 2) {
            ColumnPatch p = model.chunk(x >> 4, z >> 4);
            if (p.groundY[p.index(x, z)] <= seaY + BEACH_RISE) return "on the beach (ground within " + BEACH_RISE + " blocks of the sea, " + near + " blocks away)";
        }
        return null;
    }

    static final int SEA_MARGIN = 8, SEA_LOOK = 24, BEACH_RISE = 3;

    /** Inland water (not the sea's) in column (x, z). */
    static boolean wet(WorldModel model, int x, int z) {
        ColumnPatch p = model.chunk(x >> 4, z >> 4);
        int i = p.index(x, z);
        return p.hasWater(i) && (p.flags[i] & ColumnPatch.OCEAN) == 0;
    }

    /**
     * The sides round a village: its dry columns within `reach` of (cx, cz),
     * 4-connected, numbered from 0; water is -1. Land the water splits is two
     * sides; land that only meets round past the reach counts as two as well.
     */
    public static final class Sides {
        final int x0, z0, w;
        final int[] id;
        /** Blocks to the nearest water, NO_WATER_NEAR where there is none in the area (growth order). */
        final short[] dist;
        int count;

        Sides(WorldModel model, int cx, int cz, int reach) {
            x0 = cx - reach;
            z0 = cz - reach;
            w = 2 * reach + 1;
            id = new int[w * w];
            for (int j = 0; j < w; j++) for (int i = 0; i < w; i++) id[j * w + i] = wet(model, x0 + i, z0 + j) ? -1 : -2;
            java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
            for (int k0 = 0; k0 < id.length; k0++) {
                if (id[k0] != -2) continue;
                id[k0] = count;
                q.add(k0);
                while (!q.isEmpty()) {
                    int k = q.poll(), i = k % w, j = k / w;
                    if (i > 0 && id[k - 1] == -2) { id[k - 1] = count; q.add(k - 1); }
                    if (i < w - 1 && id[k + 1] == -2) { id[k + 1] = count; q.add(k + 1); }
                    if (j > 0 && id[k - w] == -2) { id[k - w] = count; q.add(k - w); }
                    if (j < w - 1 && id[k + w] == -2) { id[k + w] = count; q.add(k + w); }
                }
                count++;
            }
            // Blocks to the nearest water of any kind (rivers, lakes and the
            // sea: "closer to bodies of water"), 4-connected steps, over the
            // whole area (the cost counts from the village's own closest
            // approach, which may be far): one breadth-first pass from all
            // water at once. NO_WATER_NEAR where no water is in the area.
            dist = new short[w * w];
            java.util.Arrays.fill(dist, (short) NO_WATER_NEAR);
            for (int j = 0; j < w; j++) for (int i = 0; i < w; i++) {
                int x = x0 + i, z = z0 + j;
                ColumnPatch p = model.chunk(x >> 4, z >> 4);
                if (id[j * w + i] == -1 || p.hasWater(p.index(x, z))) { dist[j * w + i] = 0; q.add(j * w + i); }
            }
            while (!q.isEmpty()) {
                int k = q.poll(), i = k % w, j = k / w;
                short d = (short) (dist[k] + 1);
                if (i > 0 && dist[k - 1] > d) { dist[k - 1] = d; q.add(k - 1); }
                if (i < w - 1 && dist[k + 1] > d) { dist[k + 1] = d; q.add(k + 1); }
                if (j > 0 && dist[k - w] > d) { dist[k - w] = d; q.add(k - w); }
                if (j < w - 1 && dist[k + w] > d) { dist[k + w] = d; q.add(k + w); }
            }
        }

        /** Blocks from the nearest water (any kind) to box a; NO_WATER_NEAR if none is in the area (or a is outside it). */
        int waterDist(BoundingBox a) {
            int best = NO_WATER_NEAR;
            for (int z = a.minZ(); z <= a.maxZ(); z += 2) for (int x = a.minX(); x <= a.maxX(); x += 2) {
                int i = x - x0, j = z - z0;
                if (i >= 0 && j >= 0 && i < w && j < w) best = Math.min(best, dist[j * w + i]);
            }
            return best;
        }

        /** The side at (x, z); -1 water or out of reach. */
        public int at(int x, int z) {
            int i = x - x0, j = z - z0;
            return i < 0 || j < 0 || i >= w || j >= w ? -1 : id[j * w + i];
        }
    }
}
