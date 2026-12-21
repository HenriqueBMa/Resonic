package dev.resonic.world;

import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;

/**
 * A village's bridge over a river, laid by VillageJigsaw.tryBridges when a
 * street reaches the water: from the street's open end to where the same
 * street goes on past the water. A piece of the village like any other: kept
 * with it, built chunk by chunk (VillageBridges.build: an arched deck of
 * planks of the village's wood, stairs where it rises, fences along its sides).
 *
 * The deck: from the ground at each end, arched (a sine) so it stands
 * CLEARANCE blocks over the water's highest surface everywhere above water,
 * and never below the ground under it.
 */
public final class VillageBridgePiece extends StructurePiece {
    /** Registered in Resonic.onInitialize as resonic:village_bridge. */
    public static StructurePieceType TYPE;

    /** Deck over the water at least this much higher than its surface (one block of air between). */
    static final int CLEARANCE = 2;

    final boolean axisX;
    final int s0, s1, c, halfWidth;
    final int[] deck;
    final String wood;
    /** The block the path on the ground is laid in (VillageBridges.pathFor; saved as "Path", dirt path if missing). */
    final String path;
    /** The arch, k = s - s0 from archLo to archHi; the rest is plain path on the ground. */
    final int archLo, archHi;
    /**
     * The new style (WorldSettings.newBridges; BridgeLayout): log pillars, lanterns,
     * wood-block beams, slabs. Saved as "NewStyle" (missing: the old plank bridge),
     * with its pillar and lantern columns (k = s - s0).
     */
    final boolean newStyle;
    final int[] pillars, lanterns;

    private VillageBridgePiece(boolean axisX, int s0, int s1, int c, int halfWidth, int[] deck, String wood, String path, int archLo, int archHi,
                               boolean newStyle, int[] pillars, int[] lanterns, BoundingBox box) {
        super(TYPE, 0, box);
        this.axisX = axisX;
        this.s0 = s0;
        this.s1 = s1;
        this.c = c;
        this.halfWidth = halfWidth;
        this.deck = deck;
        this.wood = wood;
        this.path = path;
        this.archLo = archLo;
        this.archHi = archHi;
        this.newStyle = newStyle;
        this.pillars = pillars;
        this.lanterns = lanterns;
    }

    public VillageBridgePiece(CompoundTag tag) {
        super(TYPE, tag);
        axisX = tag.getBooleanOr("AxisX", true);
        s0 = tag.getIntOr("S0", 0);
        s1 = tag.getIntOr("S1", 0);
        c = tag.getIntOr("C", 0);
        halfWidth = tag.getIntOr("HalfWidth", 1);
        deck = tag.getIntArray("Deck").orElse(new int[s1 - s0 + 1]);
        wood = tag.getStringOr("Wood", "oak");
        path = tag.getStringOr("Path", "dirt_path");                          // bridges saved before paths by village
        archLo = tag.getIntOr("ArchLo", 0);
        archHi = tag.getIntOr("ArchHi", deck.length - 1);
        newStyle = tag.getBooleanOr("NewStyle", false);
        pillars = tag.getIntArray("Pillars").orElse(new int[0]);
        lanterns = tag.getIntArray("Lanterns").orElse(new int[0]);
    }

    @Override
    protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {
        tag.putBoolean("AxisX", axisX);
        tag.putInt("S0", s0);
        tag.putInt("S1", s1);
        tag.putInt("C", c);
        tag.putInt("HalfWidth", halfWidth);
        tag.putIntArray("Deck", deck);
        tag.putString("Wood", wood);
        tag.putString("Path", path);
        tag.putInt("ArchLo", archLo);
        tag.putInt("ArchHi", archHi);
        if (newStyle) {
            tag.putBoolean("NewStyle", true);
            tag.putIntArray("Pillars", pillars);
            tag.putIntArray("Lanterns", lanterns);
        }
    }

    /**
     * A bridge from a street's end `from` to `to` (the far street's start),
     * going way f: the first `pathLen` blocks from `from` a plain path on the
     * ground (the street on to the river), the rest the arch.
     */
    static VillageBridgePiece across(WorldModel model, BlockPos from, BlockPos to, Direction f, int halfWidth, String wood, String path, int archStart, int archEnd,
                                     boolean newStyle) {
        boolean axisX = f.getAxis() == Direction.Axis.X;
        int sa = axisX ? from.getX() : from.getZ(), sb = axisX ? to.getX() : to.getZ();
        int s0 = Math.min(sa, sb), s1 = Math.max(sa, sb), c = axisX ? from.getZ() : from.getX(), n = s1 - s0 + 1;
        archStart = Math.max(0, archStart);
        archEnd = Math.min(n - 1, Math.max(archStart + 1, archEnd));
        boolean fromLow = sa <= sb;                                            // `from` at s0
        // The arch, k = s - s0 from a0 to a1; outside it the path on the ground.
        int a0 = fromLow ? archStart : n - 1 - archEnd, a1 = fromLow ? archEnd : n - 1 - archStart;
        int[] ground = new int[n];
        boolean[] water = new boolean[n];
        int waterTop = Integer.MIN_VALUE, lo = Integer.MAX_VALUE;
        for (int k = 0; k < n; k++) {
            int top = Integer.MIN_VALUE;
            for (int d = -halfWidth; d <= halfWidth; d++) {
                int x = axisX ? s0 + k : c + d, z = axisX ? c + d : s0 + k;
                ColumnPatch p = model.chunk(x >> 4, z >> 4);
                int i = p.index(x, z);
                lo = Math.min(lo, p.groundY[i]);
                if (p.hasWater(i) && (p.flags[i] & ColumnPatch.OCEAN) == 0) { waterTop = Math.max(waterTop, p.waterY[i]); water[k] = true; }
                else top = Math.max(top, p.groundY[i]);
            }
            ground[k] = top;
        }
        if (newStyle) {
            // The new style's own arch, pillars and lanterns (BridgeLayout). Its
            // lanterns stand up to 3 blocks over the deck (rail, lantern): the box's
            // top, hi + 5, holds them; its bottom, the lowest ground across, the
            // pillars' feet on the river bed.
            BridgeLayout.Result r = BridgeLayout.make(n, ground, water, waterTop, a0, a1);
            if (BridgeLayout.overHighGround(r, waterTop)) return null;           // held up by high ground on its way: no bridge here
            int hi = Integer.MIN_VALUE;
            for (int y : r.deck()) hi = Math.max(hi, y);
            BoundingBox box = axisX ? new BoundingBox(s0, lo, c - halfWidth, s1, hi + 5, c + halfWidth)
                                    : new BoundingBox(c - halfWidth, lo, s0, c + halfWidth, hi + 5, s1);
            return new VillageBridgePiece(axisX, s0, s1, c, halfWidth, r.deck(), wood, path, r.a0(), r.a1(), true, r.pillars(), r.lanterns(), box);
        }
        int ya = ground[a0] == Integer.MIN_VALUE ? waterTop : ground[a0], yb = ground[a1] == Integer.MIN_VALUE ? waterTop : ground[a1];
        int span = Math.max(1, a1 - a0);
        double amp = 1;
        for (int k = a0 + 1; k < a1; k++) {
            if (!water[k]) continue;
            double t = (double) (k - a0) / span, base = ya + (yb - ya) * t;
            amp = Math.max(amp, (waterTop + CLEARANCE - base) / Math.max(0.2, Math.sin(Math.PI * t)));
        }
        int[] deck = new int[n];
        int hi = Integer.MIN_VALUE;
        for (int k = 0; k < n; k++) {
            int y;
            if (k < a0 || k > a1) {
                y = ground[k] == Integer.MIN_VALUE ? waterTop : ground[k];   // the path: on the ground
            } else {
                double t = (double) (k - a0) / span;
                y = (int) Math.round(ya + (yb - ya) * t + amp * Math.sin(Math.PI * t));
                if (ground[k] != Integer.MIN_VALUE) y = Math.max(y, ground[k]);
                if (water[k]) y = Math.max(y, waterTop + CLEARANCE);
            }
            deck[k] = y;
            hi = Math.max(hi, y);
        }
        BoundingBox box = axisX ? new BoundingBox(s0, lo, c - halfWidth, s1, hi + 5, c + halfWidth)
                                : new BoundingBox(c - halfWidth, lo, s0, c + halfWidth, hi + 5, s1);
        return new VillageBridgePiece(axisX, s0, s1, c, halfWidth, deck, wood, path, a0, a1, false, new int[0], new int[0], box);
    }

    /** The arch's area (for the recorder; the rest is path). */
    BoundingBox archBox() {
        int a = s0 + archLo, b = s0 + archHi;
        return axisX ? new BoundingBox(a, 0, c - halfWidth, b, 0, c + halfWidth) : new BoundingBox(c - halfWidth, 0, a, c + halfWidth, 0, b);
    }

    @Override
    public void postProcess(WorldGenLevel level, StructureManager structures, ChunkGenerator generator, RandomSource random,
                            BoundingBox chunkBox, ChunkPos chunkPos, BlockPos pivot) {
        WorldModel model = ResonicChunkGenerator.modelOf(level.getLevel().getChunkSource().randomState());
        if (model == null) return;
        VillageBridges.build(model, level, axisX, s0, s1, c - halfWidth, c + halfWidth, deck, wood, path, archLo, archHi,
            newStyle, pillars, lanterns, chunkBox);
    }
}
