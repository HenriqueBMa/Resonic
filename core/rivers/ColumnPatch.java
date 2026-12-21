package core.rivers;

/**
 * Final per-column data for a rectangle of blocks (normally one 16 x 16
 * chunk). This is the single source of truth the Minecraft side builds from.
 * Immutable; safe to share between threads.
 *
 * For column index i = (z - z0) * w + (x - x0):
 *   blocks with y <= groundY[i] are solid (before caves);
 *   if waterY[i] != NO_WATER, blocks groundY[i]+1 .. waterY[i] are water:
 *     groundY+1 .. poolY        still water (sources);
 *     poolY+1 .. waterY-1       falling water (only at the foot of a step);
 *     waterY, if poolY < waterY flowing water of Minecraft level flow[i]
 *                               (1 = almost full .. 7 = thinnest);
 *   (waterY = poolY for ordinary water. The flowing block lies on the pool
 *   below a river step, see RiverNetwork.Edge; groundY < poolY always.)
 *   blocks sealBottomY[i] .. groundY[i] must stay solid whatever caves and
 *   carvers do (empty range when sealBottomY > groundY).
 */
public final class ColumnPatch {
    public static final short NO_WATER = Short.MIN_VALUE;

    /** Column is in a river channel. */
    public static final int RIVER = 1;
    /** Column is lake water. */
    public static final int LAKE = 2;
    /** Column is at or below sea level and wet at sea level. */
    public static final int OCEAN = 4;
    /** Column was water but was turned into a rock by the seal pass (invariant I3). */
    public static final int ROCK = 8;
    /** Column is water or touches water; sealBottomY is meaningful. */
    public static final int SEALED = 16;
    /** Column is water of a depression lake (natural hollow, see RiverRasterizer); LAKE is set too. */
    public static final int POND = 32;
    /**
     * A river's valley or a lake's carved shore lowered this column's ground
     * by a block or more (RiverRasterizer.valleyHeight). The mod gives the
     * walls of such cuts the ground's soil instead of bare stone
     * (ResonicChunkGenerator).
     */
    public static final int CARVED = 64;
    /** Column is part of a sea stack or arch (core.terrain.Coast.guard): the mod keeps it stone, no sand or sandstone. */
    public static final int STACK = 128;

    public final int x0, z0, w, h;
    public final short[] groundY;
    public final short[] waterY;
    /** Top of the still water (see above); NO_WATER for dry columns. */
    public final short[] poolY;
    /** Minecraft level 1..7 of the flowing block at waterY when poolY < waterY, else 0. */
    public final byte[] flow;
    public final short[] sealBottomY;
    public final byte[] flags;
    /** 0..255: how much 3D overhang noise is allowed in this column (0 near water). */
    public final byte[] overhang;
    /**
     * Blocks from this column to the nearest river channel or lake water,
     * 0..127 (0 = the column is river or lake water, 127 = far or unknown).
     * Exact for rivers up to the valley radius; near lakes it is a rough
     * value (at most 8). Sea water does not count. The mod uses it to keep
     * caves from opening the surface next to rivers.
     */
    public final byte[] waterDist;
    /**
     * Coast guard (core.terrain.Coast.guard): blocks coastGuardY[i] ..
     * groundY[i] of a land column near the sea must stay solid, so caves do
     * not open beaches or stony shores, nor their cliff faces from the side
     * (the user: "dont let caves breach the surface of beaches of any
     * kind"). Short.MAX_VALUE: no guard.
     */
    public final short[] coastGuardY;
    /**
     * The walls beside deep water (core.terrain.WorldModel.walls; null until it
     * is asked): blocks wallY[i] .. groundY[i] must stay solid, down to the bed
     * of water within WorldModel.WALL_REACH blocks that lies deeper than the
     * shield's own layer: the faces beside waterfalls and deep lakes.
     * Short.MAX_VALUE: none.
     */
    public volatile short[] wallY;
    /**
     * Wave-cut notch at the foot of a sea cliff (RiverRasterizer, step 5c;
     * the hollows behind waterfalls are core.terrain.FallBlast's now):
     * blocks grottoLoY[i] .. grottoHiY[i] of the column are hollowed out
     * under its ground: water below sea level, air above (the mod,
     * ResonicChunkGenerator.carveGrottoes). Empty range (lo > hi) for none.
     * sealBottomY and coastGuardY start above grottoHiY where there is one.
     */
    public final short[] grottoLoY, grottoHiY;
    /**
     * Cave lid (core.terrain.CaveMouths): blocks capY[i] .. groundY[i] must
     * stay solid, so caves reach the surface only through the small mouths
     * where there is no lid. Short.MAX_VALUE: no lid (old worlds, water,
     * the mouths themselves).
     */
    public final short[] capY;
    /**
     * Volcanic surface rock of the column (core.terrain.Volcanoes.Field.surface):
     * one of the ROCK_ codes, 0 for none. The mod lays its blocks over the top
     * few blocks of a dry column.
     */
    public final byte[] rock;
    public static final byte ROCK_NONE = 0, ROCK_CINDER = 1, ROCK_ANDESITE = 2, ROCK_BASALT = 3, ROCK_TUFF = 4, ROCK_MAGMA = 5, ROCK_OBSIDIAN = 6,
        /** Burnt ground round lava streams: gravel and coarse dirt. */
        ROCK_ASH = 7,
        /** An impact crater's breccia, impact glass and ejecta (core.terrain.Volcanoes.IMPACT). */
        ROCK_IMPACT = 8;
    /**
     * Lava (core.terrain.LavaFlows), laid out as river water is:
     *     groundY+1 .. lavaPoolY      lava sources;
     *     lavaPoolY+1 .. lavaY-1      falling lava (a lava fall below a step);
     *     lavaY, if lavaPoolY < lavaY flowing lava of Minecraft level lavaFlow[i]
     * (lavaY = lavaPoolY for still lava). These are the states vanilla lava
     * settles into, so a block update changes nothing. NO_WATER for none. A
     * lava column has no water.
     */
    public final short[] lavaY, lavaPoolY;
    /** Minecraft level (2, 4, 6) of the flowing block at lavaY when lavaPoolY < lavaY, else 0. */
    public final byte[] lavaFlow;
    /**
     * Lava conduit under an active crater (LavaFlows): PIPE_LAVA columns are lava
     * from just above bedrock up to lavaY, PIPE_WALL columns round them solid
     * volcanic rock from there up to under their ground. 0 elsewhere.
     */
    public final byte[] pipe;
    public static final byte PIPE_NONE = 0, PIPE_LAVA = 1, PIPE_WALL = 2;
    /**
     * Lava tunnel from a flank vent to the crater's conduit (LavaFlows.tunnel):
     * lava from tunLo to tunHi under the ground, sealed by rock round it.
     * NO_WATER for none. Up to two more spans over it (tun2, tun3), apart,
     * where a column holds several: magma chambers (LavaFlows.chambers) and
     * tunnels at other heights. See tunnelSpans, addSpan.
     */
    public final short[] tunLo, tunHi, tun2Lo, tun2Hi, tun3Lo, tun3Hi;
    /**
     * No snow or ice on this column's top (core.terrain.LavaFlows): every column of
     * an active volcano's lava, its streams' crust and cooled tail, their banks and
     * burnt margin. The mod lays the volcanic rock over snow there and takes any
     * snow off after the features and the snow drift.
     */
    public final boolean[] noSnow;
    /**
     * Lava marks (core.terrain.LavaFlows): LAVA_BED, a lava flow's rock under the water
     * it ran into (the mod lays the column's rock on its bed); CHAR_TREES, a flow's
     * cooled basalt tail, where the trees it burned still stand as coal.
     */
    public final byte[] lavaMark;
    public static final byte LAVA_BED = 1, CHAR_TREES = 2;
    /** With CHAR_TREES: how hot the burnt trees got, 0 .. 7, in bits 4-6 (charHeat): hotter ones are shorter. */
    public static final int CHAR_HEAT_SHIFT = 4, CHAR_HEAT_MASK = 0x70;

    /** The burnt trees' heat (0 .. 7) in a lavaMark value. */
    public static int charHeat(byte mark) {
        return (mark & CHAR_HEAT_MASK) >> CHAR_HEAT_SHIFT;
    }
    /**
     * ROCK_IMPACT columns (core.terrain.Volcanoes.Volcano.impactBand): the rock lies
     * from rockSkip blocks under the top (ground the crater's age has given back,
     * soil and all, stays over it) down to rockReach blocks under it (exclusive).
     * Wet columns too: a crater lake's bed.
     */
    public final byte[] rockSkip, rockReach;
    /**
     * Other volcanic rock (core.terrain.Volcanoes.Volcano.naturalShare): the share,
     * 0 .. 100, of its blocks left as the ground was, more of them further from the
     * volcano's middle (the user, 2026-12-13: "make it be mixed, with more natural
     * terrain mixing in as we go farther from the center of a volcano"). 0 on lava flows.
     */
    public final byte[] rockMix;
    /** Raised onto a badlands mesa (core.terrain.WorldModel.mesas): its biome is badlands whatever the climate there says (WorldModel.gameClimate). */
    public final boolean[] mesa;
    /**
     * Rounded head of the valley below a waterfall (RiverRasterizer, step 5c'):
     * per column null, or {mirror x, mirror z, weight, cap y, side x, side z,
     * along, radius, flow x, flow z}: the ground goes back up by `weight` of the way towards the
     * finished ground at the world column (mirror x, mirror z) behind the fall's
     * lip, never over cap y; and in the corner where a valley side wall (looked
     * for in the direction side x, side z: away from the stream) meets the wall
     * at the fall (`along` blocks behind), it is rounded with that radius
     * (core.terrain.WorldModel.roundHeads fills it in). Null when no column has one.
     */
    public float[][] heads;
    /**
     * Today's glaciers (core.terrain.GlacierIce): the top of the ice over this
     * column (inclusive), laid from just over its ground or water; NO_ICE where
     * there is none. moraine: blocks the ground was raised by a moraine (its top
     * blocks are the ice's gravel and stones), SCOURED at the ice's edge where it
     * scraped the ground bare (its stones on top, not raised), 0 elsewhere. iceDebris: the ice's
     * top is a medial moraine's stones (a stripe down the glacier where two
     * streams of ice joined), 0 elsewhere.
     */
    public final short[] iceTopY;
    public final byte[] moraine, iceDebris;
    /**
     * Stony river banks (RiverRasterizer.stonyBank): how stony, 0 .. 100 (0 elsewhere). The mod
     * lays gravel, cobblestone and stone over the top 2 blocks where it is high, 1 lower, and
     * in the fringe fewer and fewer columns of them.
     */
    public final byte[] stony;
    /** moraine's value at the ice's edge: scraped bare, not raised. */
    public static final byte SCOURED = -1;
    public static final short NO_ICE = Short.MIN_VALUE;

    /** True if column i has glacier ice. */
    public boolean hasIce(int i) {
        return iceTopY[i] != NO_ICE;
    }

    ColumnPatch(int x0, int z0, int w, int h) {
        this.x0 = x0;
        this.z0 = z0;
        this.w = w;
        this.h = h;
        int n = w * h;
        groundY = new short[n];
        waterY = new short[n];
        poolY = new short[n];
        flow = new byte[n];
        sealBottomY = new short[n];
        flags = new byte[n];
        overhang = new byte[n];
        waterDist = new byte[n];
        coastGuardY = new short[n];
        java.util.Arrays.fill(coastGuardY, Short.MAX_VALUE);
        grottoLoY = new short[n];
        grottoHiY = new short[n];
        java.util.Arrays.fill(grottoLoY, Short.MAX_VALUE);
        java.util.Arrays.fill(grottoHiY, Short.MIN_VALUE);
        capY = new short[n];
        java.util.Arrays.fill(capY, Short.MAX_VALUE);
        rock = new byte[n];
        lavaY = new short[n];
        java.util.Arrays.fill(lavaY, NO_WATER);
        lavaPoolY = new short[n];
        java.util.Arrays.fill(lavaPoolY, NO_WATER);
        lavaFlow = new byte[n];
        pipe = new byte[n];
        tunLo = new short[n];
        tunHi = new short[n];
        java.util.Arrays.fill(tunLo, NO_WATER);
        java.util.Arrays.fill(tunHi, NO_WATER);
        tun2Lo = new short[n];
        tun2Hi = new short[n];
        java.util.Arrays.fill(tun2Lo, NO_WATER);
        java.util.Arrays.fill(tun2Hi, NO_WATER);
        tun3Lo = new short[n];
        tun3Hi = new short[n];
        java.util.Arrays.fill(tun3Lo, NO_WATER);
        java.util.Arrays.fill(tun3Hi, NO_WATER);
        noSnow = new boolean[n];
        lavaMark = new byte[n];
        rockSkip = new byte[n];
        rockReach = new byte[n];
        rockMix = new byte[n];
        mesa = new boolean[n];
        iceTopY = new short[n];
        java.util.Arrays.fill(iceTopY, NO_ICE);
        moraine = new byte[n];
        iceDebris = new byte[n];
        stony = new byte[n];
    }

    /** True if column i has a lava tunnel (see tunLo). */
    public boolean hasTunnel(int i) {
        return tunLo[i] != NO_WATER;
    }

    /** True if y is in one of column i's tunnel spans. */
    public boolean inTunnel(int i, int y) {
        return (tunLo[i] != NO_WATER && y >= tunLo[i] && y <= tunHi[i]) || (tun2Lo[i] != NO_WATER && y >= tun2Lo[i] && y <= tun2Hi[i])
            || (tun3Lo[i] != NO_WATER && y >= tun3Lo[i] && y <= tun3Hi[i]);
    }

    /** Column i's tunnel spans {lo, hi, lo2, hi2, lo3, hi3} (NO_WATER past the last), or null. */
    public short[] tunnelSpans(int i) {
        return hasTunnel(i) ? new short[] {tunLo[i], tunHi[i], tun2Lo[i], tun2Hi[i], tun3Lo[i], tun3Hi[i]} : null;
    }

    /** Sets column i's tunnel spans from s (tunnelSpans' form). */
    public void setTunnelSpans(int i, short[] s) {
        tunLo[i] = s[0]; tunHi[i] = s[1]; tun2Lo[i] = s[2]; tun2Hi[i] = s[3]; tun3Lo[i] = s[4]; tun3Hi[i] = s[5];
    }

    /** No spans, in tunnelSpans' form. */
    public static short[] noSpans() {
        return new short[] {NO_WATER, NO_WATER, NO_WATER, NO_WATER, NO_WATER, NO_WATER};
    }

    /**
     * Adds lava from lo to hi to spans s (tunnelSpans' form): joined to the spans
     * it touches, else a span of its own; with more spans than room, the two
     * nearest together are joined. The spans stay apart, lowest first.
     */
    public static void addSpan(short[] s, int lo, int hi) {
        int room = s.length / 2, c = 0;
        int[] a = new int[2 * room + 2];
        for (int k = 0; k < room; k++) if (s[2 * k] != NO_WATER) { a[2 * c] = s[2 * k]; a[2 * c + 1] = s[2 * k + 1]; c++; }
        a[2 * c] = lo; a[2 * c + 1] = hi; c++;
        for (int k = 1; k < c; k++) {                                              // by lowest
            int l0 = a[2 * k], h0 = a[2 * k + 1], j = k - 1;
            while (j >= 0 && a[2 * j] > l0) { a[2 * j + 2] = a[2 * j]; a[2 * j + 3] = a[2 * j + 1]; j--; }
            a[2 * j + 2] = l0; a[2 * j + 3] = h0;
        }
        int m = 0;
        for (int k = 1; k < c; k++) {                                              // join touching
            if (a[2 * k] <= a[2 * m + 1] + 1) a[2 * m + 1] = Math.max(a[2 * m + 1], a[2 * k + 1]);
            else { m++; a[2 * m] = a[2 * k]; a[2 * m + 1] = a[2 * k + 1]; }
        }
        c = m + 1;
        while (c > room) {                                                         // join the nearest two
            int best = 0;
            for (int k = 1; k < c - 1; k++) if (a[2 * k + 2] - a[2 * k + 1] < a[2 * best + 2] - a[2 * best + 1]) best = k;
            a[2 * best + 1] = Math.max(a[2 * best + 1], a[2 * best + 3]);
            for (int k = best + 1; k < c - 1; k++) { a[2 * k] = a[2 * k + 2]; a[2 * k + 1] = a[2 * k + 3]; }
            c--;
        }
        for (int k = 0; k < room; k++) {
            s[2 * k] = k < c ? (short) a[2 * k] : NO_WATER;
            s[2 * k + 1] = k < c ? (short) a[2 * k + 1] : NO_WATER;
        }
    }

    /** True if column i has a grotto (see grottoLoY). */
    public boolean hasGrotto(int i) {
        return grottoLoY[i] <= grottoHiY[i];
    }

    public int index(int x, int z) {
        return (z - z0) * w + (x - x0);
    }

    public boolean hasLava(int i) {
        return lavaY[i] != NO_WATER;
    }

    /** Minecraft LEVEL of the lava block at height y of column i: 0 source, 8 falling, 2..6 flowing; -1 none. */
    public int lavaLevel(int i, int y) {
        if (lavaY[i] == NO_WATER || y <= groundY[i] || y > lavaY[i]) return -1;
        if (y <= lavaPoolY[i]) return 0;
        if (y < lavaY[i]) return 8;
        return lavaFlow[i];
    }

    public boolean hasWater(int i) {
        return waterY[i] != NO_WATER;
    }

    /** y of the highest non-air block: water surface if wet, else ground. */
    public int surfaceY(int i) {
        return waterY[i] != NO_WATER ? Math.max(waterY[i], groundY[i]) : groundY[i];
    }

    public boolean contentEquals(ColumnPatch o) {
        return java.util.Arrays.equals(groundY, o.groundY) && java.util.Arrays.equals(waterY, o.waterY)
            && java.util.Arrays.equals(poolY, o.poolY) && java.util.Arrays.equals(flow, o.flow)
            && java.util.Arrays.equals(sealBottomY, o.sealBottomY) && java.util.Arrays.equals(flags, o.flags)
            && java.util.Arrays.equals(overhang, o.overhang) && java.util.Arrays.equals(waterDist, o.waterDist)
            && java.util.Arrays.equals(coastGuardY, o.coastGuardY)
            && java.util.Arrays.equals(grottoLoY, o.grottoLoY) && java.util.Arrays.equals(grottoHiY, o.grottoHiY)
            && java.util.Arrays.equals(capY, o.capY) && java.util.Arrays.equals(rock, o.rock)
            && java.util.Arrays.equals(lavaY, o.lavaY) && java.util.Arrays.equals(lavaPoolY, o.lavaPoolY)
            && java.util.Arrays.equals(lavaFlow, o.lavaFlow) && java.util.Arrays.equals(pipe, o.pipe)
            && java.util.Arrays.equals(tunLo, o.tunLo) && java.util.Arrays.equals(tunHi, o.tunHi)
            && java.util.Arrays.equals(tun2Lo, o.tun2Lo) && java.util.Arrays.equals(tun2Hi, o.tun2Hi)
            && java.util.Arrays.equals(tun3Lo, o.tun3Lo) && java.util.Arrays.equals(tun3Hi, o.tun3Hi)
            && java.util.Arrays.equals(noSnow, o.noSnow) && java.util.Arrays.equals(lavaMark, o.lavaMark) && java.util.Arrays.equals(rockSkip, o.rockSkip) && java.util.Arrays.equals(rockReach, o.rockReach) && java.util.Arrays.equals(rockMix, o.rockMix) &&java.util.Arrays.equals(mesa, o.mesa)
            && java.util.Arrays.equals(stony, o.stony);
    }
}
