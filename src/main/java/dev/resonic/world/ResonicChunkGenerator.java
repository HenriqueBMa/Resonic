package dev.resonic.world;

import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import dev.resonic.world.density.ResonicDensity;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.minecraft.util.Util;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.levelgen.BelowZeroRetrogen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/**
 * Vanilla's noise generator plus two block passes. Terrain shape, caves,
 * aquifers, ores, surface rules, features and structures are all vanilla
 * machinery driven by our density functions and biome source.
 *
 * Why the passes exist: the vanilla aquifer cannot hold a per-column water
 * level above sea level, so river and lake water is placed from ColumnPatch
 * (the generator's single source of truth) after the noise step, and
 * restored after carvers, which would otherwise cut gaps into rivers.
 */
public final class ResonicChunkGenerator extends NoiseBasedChunkGenerator {
    public static final MapCodec<ResonicChunkGenerator> CODEC = RecordCodecBuilder.mapCodec(i -> i.group(
        BiomeSource.CODEC.fieldOf("biome_source").forGetter(g -> g.getBiomeSource()),
        NoiseGeneratorSettings.CODEC.fieldOf("settings").forGetter(g -> g.generatorSettings()),
        ResonicCustom.CODEC.optionalFieldOf("resonic").forGetter(g -> g.custom)
    ).apply(i, i.stable(ResonicChunkGenerator::new)));

    private static final BlockState WATER = Blocks.WATER.defaultBlockState();

    /** Settings chosen on the Customize screen; empty = use resonic.json as it is. */
    private final Optional<ResonicCustom> custom;

    public ResonicChunkGenerator(BiomeSource biomeSource, Holder<NoiseGeneratorSettings> settings, Optional<ResonicCustom> custom) {
        super(biomeSource, settings);
        this.custom = custom;
    }

    public Optional<ResonicCustom> custom() {
        return custom;
    }

    public ResonicChunkGenerator withCustom(ResonicCustom c) {
        return new ResonicChunkGenerator(getBiomeSource(), generatorSettings(), Optional.of(c));
    }

    /**
     * Vanilla fills chunk biomes through NoiseChunk.cachedClimateSampler, whose
     * entries are cache wrappers around our density functions. ResonicBiomeSource
     * finds the world model through the UNWRAPPED sampler, so with the vanilla
     * call it saw no model and returned its fallback (plains everywhere, while
     * structures, which use the unwrapped sampler, got the right biomes).
     * Same code as vanilla, but with randomState.sampler().
     */
    @Override
    public CompletableFuture<ChunkAccess> createBiomes(RandomState randomState, Blender blender, StructureManager structureManager, ChunkAccess chunk) {
        if (modelOf(randomState) == null) return super.createBiomes(randomState, blender, structureManager, chunk);
        return CompletableFuture.supplyAsync(() -> {
            BiomeResolver resolver = BelowZeroRetrogen.getBiomeResolver(blender.getBiomeResolver(getBiomeSource()), chunk);
            chunk.fillBiomesFromNoise(resolver, randomState.sampler());
            return chunk;
        }, Util.backgroundExecutor().forName("init_biomes"));
    }

    @Override
    protected MapCodec<? extends ChunkGenerator> codec() {
        return CODEC;
    }

    /**
     * The WorldModel a RandomState was bound to, or null if its router is not
     * ours. RandomState strips cache markers when it builds the climate
     * sampler, so the continentalness entry is our ClimateDensity itself.
     */
    public static WorldModel modelOf(RandomState randomState) {
        return randomState.sampler().continentalness() instanceof ResonicDensity d ? d.model() : null;
    }

    @Override
    public CompletableFuture<ChunkAccess> fillFromNoise(Blender blender, RandomState randomState, StructureManager structureManager, ChunkAccess chunk) {
        return super.fillFromNoise(blender, randomState, structureManager, chunk).thenApply(c -> {
            WorldModel model = modelOf(randomState);
            if (model != null) placeWater(model, c);
            return c;
        });
    }

    @Override
    public void buildSurface(WorldGenRegion region, StructureManager structureManager, RandomState randomState, ChunkAccess chunk) {
        super.buildSurface(region, structureManager, randomState, chunk);
        WorldModel model = modelOf(randomState);
        if (model != null) {
            soilCarvedWalls(model, chunk);
            badlandsFloors(model, chunk);
            rockCoastCliffs(model, chunk);
            stoneStacks(model, chunk);
            volcanicRock(model, chunk);
            lavaPipes(model, chunk);
            lavaTunnels(model, chunk);
            riftLava(model, chunk);
            carveGrottoes(model, chunk);
            fallBlasts(model, chunk);
            moraineStones(model, chunk);
            stonyBanks(model, chunk);
        }
    }

    /**
     * Stony river banks (ColumnPatch.stony, core.rivers.RiverRasterizer.stonyBank): the
     * top blocks of the ground, where they are soil or sand, become gravel mostly,
     * cobblestone and stone (riverStone): 3 blocks deep where the bank is stoniest (STONY_DEEP),
     * 2 elsewhere, and under STONY_FULL fewer and fewer columns (stonyTop), so a stony stretch
     * fades out. Rock, ice and anything placed already stay.
     *
     * Sugar cane: on stones it cannot grow, so vanilla's patches leave stony shores bare
     * (the user, 2026-12-20: "this lowers sugarcane amounts, put more sugar cane in the
     * generation as needed so it exists in the same amount (locally)"). Here its patches
     * are laid again the way vanilla lays them (stonyCane), each try kept only on a
     * stony shore column, which keeps its soil top for the cane: the same amount of
     * cane on stony shores as vanilla gives on soil ones, and nowhere else more.
     */
    private static void stonyBanks(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        int minY = chunk.getMinY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int[] cane = stonyCane(model, chunk);
        for (int i = 0; i < 256; i++) {
            if (!stonyTop(model, p, i) || p.moraine[i] != 0 || p.hasIce(i)) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4), top = p.groundY[i];
            if (onBeach(chunk, x, top, z)) continue;
            // 2 to 3 blocks down, not a skin over the soil (the user, 2026-12-20: "dont just place it on top of dirt,
            // make it extend 2-3 blocks down").
            int depth = p.stony[i] >= STONY_DEEP ? 3 : 2;
            for (int d = cane[i] > 0 ? 1 : 0; d < depth && top - d > minY; d++) {
                BlockState s = chunk.getBlockState(pos.set(x, top - d, z));
                if (!isLooseGround(s)) break;
                chunk.setBlockState(pos, riverStone(x, top - d, z), 0);
            }
            if (cane[i] > 0 && isLooseGround(chunk.getBlockState(pos.set(x, top, z))))
                for (int y = top + 1; y <= top + cane[i] && y < chunk.getMaxY(); y++) {
                    if (!chunk.getBlockState(pos.set(x, y, z)).isAir()) break;
                    chunk.setBlockState(pos, Blocks.SUGAR_CANE.defaultBlockState(), 0);
                }
        }
    }

    /** ColumnPatch.stony from which a column always has stones, and the second block of them (stonyBanks). */
    static final int STONY_FULL = 30, STONY_DEEP = 65;

    /** True if column i of p gets stones on top (stonyBanks): always from STONY_FULL, under it by chance. */
    private static boolean stonyTop(WorldModel model, ColumnPatch p, int i) {
        int v = p.stony[i];
        if (v <= 0) return false;
        if (v >= STONY_FULL) return true;
        return core.util.Hash.unit(core.util.Hash.of(model.seed ^ 0x53544E46L, p.x0 + (i & 15), p.z0 + (i >> 4))) * STONY_FULL < v;
    }

    /**
     * Sugar cane on stony shores (stonyBanks): per column of this chunk, the height of cane
     * to grow there (0: none). Vanilla's patch of cane (patch_sugar_cane*): one chance in
     * RARITY per chunk (by biome: every chunk in deserts, 1 in 3 in swamps, 1 in 5 in
     * badlands, 1 in 6 elsewhere), 20 tries round a spot in the chunk, each up to 3 blocks
     * off each way (vanilla's triangular spread 7), cane 2 to 4 tall where the ground has
     * water beside it at its level. The patches of this chunk and its 8 neighbours are laid
     * (they spill over) from the seed, and the tries landing here kept on a stony shore
     * column; whether a column is one is read from the WorldModel, so chunk order does not matter.
     */
    private static int[] stonyCane(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        int[] out = new int[256];
        boolean any = false;
        for (int i = 0; i < 256 && !any; i++) any = p.stony[i] > 0;
        if (!any) return out;
        for (int nz = -1; nz <= 1; nz++)
            for (int nx = -1; nx <= 1; nx++) {
                long h = core.util.Hash.of(model.seed ^ 0x43414E45L, cx + nx, cz + nz);
                double roll = core.util.Hash.unit(h);                          // the patch is there if roll < 1 / rarity (per try's biome)
                int ox = ((cx + nx) << 4) + (int) (16 * core.util.Hash.unit(core.util.Hash.mix(h + 1)));
                int oz = ((cz + nz) << 4) + (int) (16 * core.util.Hash.unit(core.util.Hash.mix(h + 2)));
                for (int t = 0; t < 20; t++) {
                    long ht = core.util.Hash.of(h, 0x54525931L, t);
                    int x = ox + spread(ht, 0), z = oz + spread(ht, 2);
                    if (x < x0 || z < z0 || x >= x0 + 16 || z >= z0 + 16) continue;
                    int i = ((z - z0) << 4) | (x - x0);
                    if (out[i] > 0 || p.hasWater(i) || !stonyTop(model, p, i) || roll * caneRarity(chunk, x, p.groundY[i], z) >= 1) continue;
                    if (!waterBeside(model, x, z, p.groundY[i])) continue;
                    out[i] = 2 + (int) (3 * Math.pow(core.util.Hash.unit(core.util.Hash.mix(ht + 5)), 2));
                }
            }
        return out;
    }

    /** One axis of vanilla's random patch spread 7: rand(0..3) - rand(0..3) (stonyCane). */
    private static int spread(long h, int k) {
        return (int) (4 * core.util.Hash.unit(core.util.Hash.mix(h + k))) - (int) (4 * core.util.Hash.unit(core.util.Hash.mix(h + k + 1)));
    }

    /** Vanilla's rarity of sugar cane patches in the biome at (x, y, z) (stonyCane). */
    private static int caneRarity(ChunkAccess chunk, int x, int y, int z) {
        String b = chunk.getNoiseBiome(x >> 2, y >> 2, z >> 2).unwrapKey().map(k -> k.identifier().getPath()).orElse("");
        if (b.equals("desert")) return 1;
        if (b.contains("swamp")) return 3;
        if (b.contains("badlands")) return 5;
        return 6;
    }

    /** True if a 4-neighbour of column (x, z) has water at height y, beside its ground block (stonyCane). */
    private static boolean waterBeside(WorldModel model, int x, int z, int y) {
        for (int k = 0; k < 4; k++) {
            int qx = x + (k == 0 ? 1 : k == 1 ? -1 : 0), qz = z + (k == 2 ? 1 : k == 3 ? -1 : 0);
            ColumnPatch q = model.chunk(qx >> 4, qz >> 4);
            int j = q.index(qx, qz);
            if (q.hasWater(j) && q.groundY[j] < y && q.waterY[j] >= y) return true;
        }
        return false;
    }

    /**
     * Soil and sand a stony bank replaces (stonyBanks). Not red sand, nor sand in a beach biome
     * (the user, 2026-12-20: "stone banks shouldt replace redsand or beach sand (replacing bank sand is fine)").
     */
    private static boolean isLooseGround(BlockState s) {
        return s.is(net.minecraft.tags.BlockTags.DIRT) || s.is(Blocks.SAND) || s.is(Blocks.CLAY) || s.is(Blocks.MUD);
    }

    /** True if column (x, z) at height y is in a beach biome, whose sand stony banks leave (stonyBanks). */
    private static boolean onBeach(ChunkAccess chunk, int x, int y, int z) {
        return chunk.getNoiseBiome(x >> 2, y >> 2, z >> 2).unwrapKey().map(k -> k.identifier().getPath().contains("beach")).orElse(false);
    }

    /** A stony bank's block at (x, y, z): gravel mostly, cobblestone, stone, a little mossy cobblestone. */
    static BlockState riverStone(int x, int y, int z) {
        double u = core.util.Hash.unit(core.util.Hash.of(0x52535431L, x, y, z));
        return u < 0.55 ? Blocks.GRAVEL.defaultBlockState() : u < 0.78 ? Blocks.COBBLESTONE.defaultBlockState()
            : u < 0.94 ? Blocks.STONE.defaultBlockState() : Blocks.MOSSY_COBBLESTONE.defaultBlockState();
    }

    /**
     * Moraines (core.terrain.GlacierIce): the top blocks of the ground a glacier
     * raised where it ends, to MORAINE_SOIL under the raised part, are its gravel and
     * stones: gravel mostly, cobblestone, stone and andesite. Snow on them stays. So are
     * the top MORAINE_SOIL blocks at the ice's edge (ColumnPatch.SCOURED): no grass
     * touches a glacier.
     */
    private static void moraineStones(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        int minY = chunk.getMinY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            if (p.moraine[i] == 0) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4), top = p.groundY[i];
            int depth = p.moraine[i] > 0 ? p.moraine[i] + MORAINE_SOIL : MORAINE_SOIL;   // ColumnPatch.SCOURED: the ice's edge, scraped bare
            for (int d = 0; d < depth && top - d > minY; d++) {
                BlockState s = chunk.getBlockState(pos.set(x, top - d, z));
                if (isSnowOrIce(s)) continue;
                if (!s.isSolidRender() || !s.getFluidState().isEmpty() || s.is(Blocks.BEDROCK)) break;
                chunk.setBlockState(pos, morainePiece(x, top - d, z), 0);
            }
        }
    }

    /** Blocks of moraine stones under the raised ground (moraineStones). */
    static final int MORAINE_SOIL = 2;

    /**
     * Today's glaciers (core.terrain.GlacierIce): ice from just over each column's
     * ground (over its water: rivers run on under the ice and come out at its end)
     * up to ColumnPatch.iceTopY. A snow block on top (and a snow layer over it where it
     * snows), then packed ice, and blue ice here and there from BLUE_ICE_DEPTH under the top. Last of the decoration, after
     * the snow drift and the steep slopes' bare rock (which would have taken the
     * ice off near the ground and left the rest hanging); plants, trees and snow in
     * its way are replaced, other blocks (structures) left.
     */
    private static void glacierIce(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        int minY = chunk.getMinY(), maxY = chunk.getMaxY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState snow = Blocks.SNOW_BLOCK.defaultBlockState(), packed = Blocks.PACKED_ICE.defaultBlockState(), blue = Blocks.BLUE_ICE.defaultBlockState();
        for (int i = 0; i < 256; i++) {
            if (!p.hasIce(i)) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4);
            int top = Math.min(p.iceTopY[i], maxY - 1);
            int base;
            if ((p.flags[i] & ColumnPatch.OCEAN) != 0)                    // a tongue over the sea: into the water too, not down to its floor
                base = Math.max(p.groundY[i], p.waterY[i] - Math.min(core.terrain.GlacierIce.SUBMERGED, top - p.waterY[i]));
            else base = p.hasWater(i) ? Math.max(p.groundY[i], p.waterY[i]) : p.groundY[i];
            // Down to the ground as it now stands: on steep ground the snow there was taken off down to the
            // rock (bareSteepSlopes), several blocks under groundY, and the ice laid from over groundY left that
            // air under it (the user, 2026-12-14, seed 8317323420296911059 at -13445 185 7093: "tons of air
            // blocks between the glacier and the ground").
            if (!p.hasWater(i) && (p.flags[i] & ColumnPatch.OCEAN) == 0)
                for (int d = 0; d < ICE_FILL_DOWN && base > minY + 1; d++) {
                    BlockState s = chunk.getBlockState(pos.set(x, base, z));
                    if (!(s.isAir() || s.is(Blocks.SNOW) || (s.canBeReplaced() && s.getFluidState().isEmpty()))) break;
                    base--;
                }
            boolean debris = p.iceDebris[i] != 0;
            for (int y = Math.max(base + 1, minY); y <= top; y++) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (!(s.isAir() || s.canBeReplaced() || isSnowOrIce(s) || isTree(s) || isPlant(s))) continue;
                int depth = top - y;
                BlockState b = debris && depth <= 1 ? morainePiece(x, y, z)
                    : depth == 0 ? snow
                    : depth >= BLUE_ICE_DEPTH && core.util.Hash.unit(core.util.Hash.of(0x424C5545L, x >> 2, y >> 1, z >> 2)) < 0.4 ? blue : packed;
                chunk.setBlockState(pos, b, 0);
            }
            // The ground the ice moves over is scoured: no soil or grass under it.
            if (base <= p.groundY[i] && base > minY) {
                BlockState s = chunk.getBlockState(pos.set(x, base, z));
                if (s.is(net.minecraft.tags.BlockTags.DIRT) || s.is(Blocks.SNOW_BLOCK)) chunk.setBlockState(pos, morainePiece(x, base, z), 0);
            }
            // Nothing grows on the ice (the user, 2026-12-11: the moving ice would have taken the trees):
            // plants, trees and their leaves over it off (snow layers stay).
            for (int y = top + 1; y <= Math.min(top + TREE_CLEAR, maxY - 1); y++) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (s.isAir() || s.is(Blocks.SNOW) || !s.getFluidState().isEmpty()) continue;
                if (s.canBeReplaced() || isTree(s) || isPlant(s)) chunk.setBlockState(pos, Blocks.AIR.defaultBlockState(), 0);
            }
            // A layer of snow on the ice where it is cold enough to snow (the user, 2026-12-13: "apply 1 layer
            // of snow on top of glacier snow, as that already happens when it begins to snow").
            if (!debris && top + 1 < maxY && chunk.getBlockState(pos.set(x, top + 1, z)).isAir()
                && chunk.getNoiseBiome(x >> 2, (top + 1) >> 2, z >> 2).value().coldEnoughToSnow(pos, model.settings.seaLevel))
                chunk.setBlockState(pos, Blocks.SNOW.defaultBlockState(), 0);
        }
    }

    /** How far under a column's groundY the ice goes down through air to the ground (glacierIce). */
    static final int ICE_FILL_DOWN = 12;
    /** Blocks over the ice cleared of trees and plants (glacierIce). */
    static final int TREE_CLEAR = 40;

    /**
     * Plants that break when pushed (flowers, pink petals, leaf litter, bushes ...): not all are
     * replaceable, so the ice went round them (the user, 2026-12-14: "this glacier isnt breaking cerry
     * flowers it goes over").
     */
    private static boolean isPlant(BlockState s) {
        return !s.isAir() && s.getFluidState().isEmpty() && !s.isSolidRender()
            && s.getPistonPushReaction() == net.minecraft.world.level.material.PushReaction.DESTROY;
    }

    private static boolean isTree(BlockState s) {
        return s.is(net.minecraft.tags.BlockTags.LEAVES) || s.is(net.minecraft.tags.BlockTags.LOGS) || s.is(Blocks.VINE)
            || s.is(Blocks.MUSHROOM_STEM) || s.is(Blocks.BROWN_MUSHROOM_BLOCK) || s.is(Blocks.RED_MUSHROOM_BLOCK) || s.is(Blocks.BAMBOO)
            || s.is(Blocks.MOSS_CARPET) || s.is(Blocks.BEE_NEST);
    }

    /** A moraine's stone at (x, y, z): gravel mostly, cobblestone, stone and andesite. */
    static BlockState morainePiece(int x, int y, int z) {
        double u = core.util.Hash.unit(core.util.Hash.of(0x4D4F5241L, x, y, z));
        return u < 0.5 ? Blocks.GRAVEL.defaultBlockState() : u < 0.72 ? Blocks.COBBLESTONE.defaultBlockState()
            : u < 0.86 ? Blocks.STONE.defaultBlockState() : Blocks.ANDESITE.defaultBlockState();
    }

    /** Blue ice only this far under a glacier's top (glacierIce). */
    static final int BLUE_ICE_DEPTH = 6;

    /**
     * The hollow each waterfall blasts into the ground where it lands (core
     * FallBlast): solid blocks it removes become water at or below the level
     * of the water the fall lands in, air above. After the surface rules, so
     * the hollow's walls are the soil and rock inside the ground. Bedrock
     * stays, and so do blocks that are already air or liquid.
     */
    private void fallBlasts(WorldModel model, ChunkAccess chunk) {
        int minY = chunk.getMinY(), maxY = chunk.getMaxY();
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        java.util.List<long[]> opened = new java.util.ArrayList<>();
        ColumnPatch p = model.chunk(chunk.getPos().x, chunk.getPos().z);
        // Where grass grows on this ground: the column's own top (as the surface
        // rules left it, before the blast) or one of its 4 neighbours' in the chunk.
        boolean[] grassy = new boolean[256];
        for (int i = 0; i < 256; i++) {
            int x = chunk.getPos().getMinBlockX() + (i & 15), z = chunk.getPos().getMinBlockZ() + (i >> 4);
            grassy[i] = chunk.getBlockState(pos.set(x, p.groundY[i], z)).is(Blocks.GRASS_BLOCK);
        }
        core.terrain.FallBlast.carve(model, chunk.getPos().x, chunk.getPos().z, (x, y, z, water) -> {
            if (y <= minY || y > maxY) return;
            BlockState st = chunk.getBlockState(pos.set(x, y, z));
            if (st.isAir() || !st.getFluidState().isEmpty() || st.is(Blocks.BEDROCK)) return;
            chunk.setBlockState(pos, water ? WATER : air);
            if (!water) opened.add(new long[] {x, y, z});
        });
        // Holes the smoothing pass fills (FallBlast.smooth): a copy of a solid
        // neighbour in the chunk, the one below first, then the sides, then above.
        java.util.List<long[]> holes = new java.util.ArrayList<>();
        core.terrain.FallBlast.fills(model, chunk.getPos().x, chunk.getPos().z, (x, y, z) -> holes.add(new long[] {x, y, z}));
        int hx0 = chunk.getPos().getMinBlockX(), hz0 = chunk.getPos().getMinBlockZ();
        for (long[] h : holes) {
            int x = (int) h[0], y = (int) h[1], z = (int) h[2];
            if (y <= minY || y >= maxY || !chunk.getBlockState(pos.set(x, y, z)).isAir()) continue;
            BlockState copy = null;
            for (int ey = -1; ey <= 1 && copy == null; ey++)
                for (int ez = -1; ez <= 1 && copy == null; ez++)
                    for (int ex = -1; ex <= 1 && copy == null; ex++) {
                        int ax = x + ex, az = z + ez;
                        if ((ex | ey | ez) == 0 || ax < hx0 || ax > hx0 + 15 || az < hz0 || az > hz0 + 15) continue;
                        BlockState st = chunk.getBlockState(pos.set(ax, y + ey, az));
                        if (!st.isAir() && st.getFluidState().isEmpty() && st.isSolid()) copy = st;
                    }
            if (copy == null) copy = Blocks.STONE.defaultBlockState();
            if (copy.is(Blocks.GRASS_BLOCK) && !chunk.getBlockState(pos.set(x, y + 1, z)).isAir()) copy = Blocks.DIRT.defaultBlockState();
            chunk.setBlockState(pos.set(x, y, z), copy);
        }
        // Dirt left open to the sky by the blast turns to grass where grass grows
        // round it (the user, 2026-12-10: "exposed dirt blocks should be grass
        // blocks if allowed"). Under water it stays dirt.
        for (long[] o : opened) {
            int x = (int) o[0], y = (int) o[1] - 1, z = (int) o[2];
            if (y <= minY || !chunk.getBlockState(pos.set(x, y, z)).is(Blocks.DIRT) || !chunk.getBlockState(pos.set(x, y + 1, z)).isAir()) continue;
            int lx = x & 15, lz = z & 15;
            boolean grass = grassy[(lz << 4) | lx] || (lx > 0 && grassy[(lz << 4) | (lx - 1)]) || (lx < 15 && grassy[(lz << 4) | (lx + 1)])
                || (lz > 0 && grassy[((lz - 1) << 4) | lx]) || (lz < 15 && grassy[((lz + 1) << 4) | lx]);
            if (grass) chunk.setBlockState(pos.set(x, y, z), Blocks.GRASS_BLOCK.defaultBlockState());
        }
        // The falling water wears the soil away down to the rock (the user,
        // 2026-12-10: "it is understood it has high erosion, so turn its inner
        // dirt blocks inside it to stone (the one closest to the waterfall),
        // dont change the top blocks (grass)"): dirt touching the blasted hollow
        // becomes stone, unless it is the ground's top (open to the sky above).
        // The hollow's cells next to the chunk too (its neighbours' blasts).
        java.util.Set<Long> hollow = new java.util.HashSet<>();
        int bx0 = chunk.getPos().getMinBlockX(), bz0 = chunk.getPos().getMinBlockZ();
        for (int dz = -1; dz <= 1; dz++)
            for (int dx = -1; dx <= 1; dx++)
                core.terrain.FallBlast.carve(model, chunk.getPos().x + dx, chunk.getPos().z + dz, (x, y, z, water) -> {
                    if (x >= bx0 - 1 && x <= bx0 + 16 && z >= bz0 - 1 && z <= bz0 + 16) hollow.add(BlockPos.asLong(x, y, z));
                });
        if (hollow.isEmpty()) return;
        BlockState stone = Blocks.STONE.defaultBlockState();
        int[][] six = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        java.util.List<long[]> worn = new java.util.ArrayList<>();
        for (long h : hollow) {
            int hx = BlockPos.getX(h), hy = BlockPos.getY(h), hz = BlockPos.getZ(h);
            for (int[] d : six) {
                int x = hx + d[0], y = hy + d[1], z = hz + d[2];
                if (x < bx0 || x > bx0 + 15 || z < bz0 || z > bz0 + 15 || y <= minY || y >= maxY) continue;
                BlockState st = chunk.getBlockState(pos.set(x, y, z));
                if (!st.is(Blocks.DIRT) && !st.is(Blocks.COARSE_DIRT) && !st.is(Blocks.ROOTED_DIRT)) continue;
                if (chunk.getBlockState(pos.set(x, y + 1, z)).isAir()) continue;          // the top: left as it is
                worn.add(new long[] {x, y, z});
            }
        }
        for (long[] w : worn) chunk.setBlockState(pos.set((int) w[0], (int) w[1], (int) w[2]), stone);
    }

    /**
     * Wave-cut notches at the foot of sea cliffs and stacks (ColumnPatch.
     * grottoLoY, core RiverRasterizer step 5c): the blocks of the range become
     * water below sea level and air above it. After the surface rules, so the
     * notch's floor and walls are the rock inside the cliff (cut before them,
     * its floor would count as a surface and get the beach's sand). Seals and
     * the coast guard start above the notch, so later passes leave it open.
     */
    private void carveGrottoes(WorldModel model, ChunkAccess chunk) {
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        ColumnPatch p = model.chunk(chunk.getPos().x, chunk.getPos().z);
        int minY = chunk.getMinY(), maxY = chunk.getMaxY(), sea = getSeaLevel();
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            if (!p.hasGrotto(i)) continue;
            for (int y = Math.max(minY, p.grottoLoY[i]); y <= Math.min(maxY, p.grottoHiY[i]); y++) {
                chunk.setBlockState(pos.set(x0 + (i & 15), y, z0 + (i >> 4)), y < sea ? WATER : air);
            }
        }
    }

    /** A column standing at least this many blocks above a neighbour is part of a cliff (rockCoastCliffs, CreekDisks). */
    public static final int CLIFF_STEP = 3;

    /**
     * Outside deserts a coastal column also counts as cliff (rockCoastCliffs) when it stands
     * SAND_TOP blocks or more over the sea on ground climbing SAND_SLOPE blocks a block or more
     * (over 2 blocks each side): a cliff built of 1 and 2 block steps kept the beach's sand.
     */
    static final int SAND_TOP = 3;
    static final double SAND_SLOPE = 1.0;

    /** How many blocks the ground climbs per block at (x, z), the steeper way across it, over 2 blocks each side. */
    static double slope(WorldModel model, int x, int z) {
        double gx = (groundAt(model, x + 2, z) - groundAt(model, x - 2, z)) / 4.0;
        double gz = (groundAt(model, x, z + 2) - groundAt(model, x, z - 2)) / 4.0;
        return Math.max(Math.abs(gx), Math.abs(gz));
    }

    /** Lowest surface (ground, or water where there is water) of the 4 neighbours of column (x, z), from ColumnPatch. */
    public static int lowestNeighbourSurface(WorldModel model, int x, int z) {
        int low = Integer.MAX_VALUE;
        for (int k = 0; k < 4; k++) {
            int nx = x + NX[k], nz = z + NZ[k];
            ColumnPatch q = model.chunk(nx >> 4, nz >> 4);
            int j = ((nz & 15) << 4) | (nx & 15);
            low = Math.min(low, q.hasWater(j) ? Math.max(q.waterY[j], q.groundY[j]) : q.groundY[j]);
        }
        return low;
    }

    /**
     * Beach sand only on beaches, not up the cliffs beside them (the user:
     * "there is sand all the way up in the beach cliffs"). Biomes are chosen
     * on a 4-block grid and blended about 2 blocks either way, and the beach
     * biome's surface rule lays sand on the top blocks of every column it
     * holds; the columns of a cliff face next to a beach stand blocks above
     * one another, so their sand showed all the way up the face. Here a
     * coastal column (within the coast guard, core.terrain.Coast.guard)
     * standing at least CLIFF_STEP blocks above a neighbour (its ground or
     * water) gets, instead of its sand, the rock under that sand: stone, or
     * sandstone in deserts; stone if there is nothing solid. Outside deserts
     * (the user, 2026-12-12: "stone cliffs still bring up sand and
     * sandstone") every sand and sandstone block of the face, down to the
     * lowest neighbour, is stone, and steep banks (SAND_TOP, SAND_SLOPE) count
     * as cliffs too. Neighbours come from ColumnPatch, so the result does not
     * depend on chunk order.
     */
    private void rockCoastCliffs(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        BlockState stone = generatorSettings().value().defaultBlock();
        int minY = chunk.getMinY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            if (p.hasWater(i) || p.coastGuardY[i] > p.groundY[i]) continue;   // water, or not by the sea
            int x = x0 + (i & 15), z = z0 + (i >> 4), top = p.groundY[i];
            int low = lowestNeighbourSurface(model, x, z);
            boolean cliff = low <= top - CLIFF_STEP;
            boolean hot = model.isHot(x + 0.5, z + 0.5);
            if (!cliff && (hot || top < getSeaLevel() + SAND_TOP || slope(model, x, z) < SAND_SLOPE)) continue;   // not a cliff nor a steep bank
            if (!hot) {
                // Outside the deserts the whole face is stone (the user, 2026-12-12: "stone cliffs still bring
                // up sand and sandstone": the beach's sandstone under its sand showed down the face).
                for (int yy = top; yy > Math.max(minY, low); yy--) {
                    BlockState s = chunk.getBlockState(pos.set(x, yy, z));
                    if (isLooseSand(s) || s.is(Blocks.SANDSTONE) || s.is(Blocks.RED_SANDSTONE)) chunk.setBlockState(pos, stone);
                }
                continue;
            }
            int y = top;
            while (y > minY && isLooseSand(chunk.getBlockState(pos.set(x, y, z)))) y--;
            if (y == top) continue;                                           // no sand on top
            BlockState rock = chunk.getBlockState(pos.set(x, y, z));
            if (!(rock.is(stone.getBlock()) || rock.is(Blocks.SANDSTONE) || rock.is(Blocks.RED_SANDSTONE) || rock.is(Blocks.DEEPSLATE))) rock = stone;
            for (int yy = top; yy > y; yy--) chunk.setBlockState(pos.set(x, yy, z), rock);
        }
    }

    /**
     * Sea stacks and arches (ColumnPatch.STACK) are stone through (the user:
     * "dont let sandstone spawn on them so they look more like stone
     * cliffs"): biomes come on a 4-block grid, and a narrow stack often
     * takes the beach's or the desert's surface (sand over sandstone). Every
     * sand, red sand, sandstone and red sandstone block of the column, from
     * its top down to STACK_STONE_BELOW under sea level, becomes the default
     * stone.
     */
    private void stoneStacks(WorldModel model, ChunkAccess chunk) {
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        ColumnPatch p = model.chunk(chunk.getPos().x, chunk.getPos().z);
        BlockState stone = generatorSettings().value().defaultBlock();
        int bottom = Math.max(chunk.getMinY(), getSeaLevel() - STACK_STONE_BELOW);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            if ((p.flags[i] & ColumnPatch.STACK) == 0) continue;
            for (int y = Math.min(p.groundY[i], chunk.getMaxY()); y >= bottom; y--) {
                BlockState s = chunk.getBlockState(pos.set(x0 + (i & 15), y, z0 + (i >> 4)));
                if (isLooseSand(s) || s.is(Blocks.SANDSTONE) || s.is(Blocks.RED_SANDSTONE)) chunk.setBlockState(pos, stone);
            }
        }
    }

    private static final int STACK_STONE_BELOW = 16;

    /**
     * Red sand on badlands' low ground (the user, 2026-12-07: "there should be
     * more red sand at the bottom ground of badlands, I'm seeing almost only
     * terracota there"). Vanilla lays red sand only on floors under y 74 and
     * terracotta above; its badlands sit near that height, Resonic's lie
     * higher, as hills, so nearly all of them came out terracotta. Here the
     * line is drawn against the land around instead: a gentle badlands column
     * lower than the mean ground of a ring BADLANDS_RING out (give or take
     * BADLANDS_WOBBLE, from noise, so the edge wanders) gets red sand
     * BADLANDS_SAND deep, over a block of red sandstone, in place of its
     * terracotta. Slopes and hilltops keep their bands.
     *
     * The ring's mean is taken round each chunk corner and blended across the
     * chunk (one mean per chunk, until 2026-12-08, drew the sand's edge along
     * chunk borders in straight lines; the user: "terracona and red sand be
     * greately defined by chunk borders"). And the sand climbs BADLANDS_CLIMB
     * (2 or 3, from noise) blocks up the slope from such a floor within
     * BADLANDS_CLIMB_R blocks (the user, same day: "let red sand climb
     * terraces at least 2-3 blocks, so they dont stop right when the terrace
     * starts").
     */
    private void badlandsFloors(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState sand = Blocks.RED_SAND.defaultBlockState(), sandstone = Blocks.RED_SANDSTONE.defaultBlockState();
        // Ground and water over the chunk and a margin (floors BADLANDS_CLIMB_R out, each tested against its neighbours).
        final int M = BADLANDS_CLIMB_R + 1, W = 16 + 2 * M;
        int[] gr = null; boolean[] wet = null;
        byte[] floor = null;                                            // 0 unknown, 1 floor, 2 not
        java.util.Map<Long, Double> corners = new java.util.HashMap<>();
        for (int i = 0; i < 256; i++) {
            if (p.hasWater(i) || p.hasLava(i) || p.rock[i] != ColumnPatch.ROCK_NONE) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4), g = p.groundY[i];
            if (!chunk.getBlockState(pos.set(x, g, z)).is(net.minecraft.tags.BlockTags.TERRACOTTA)) continue;
            if (!chunk.getNoiseBiome(x >> 2, (g + 1) >> 2, z >> 2).is(net.minecraft.tags.BiomeTags.IS_BADLANDS)) continue;
            if (gr == null) {
                gr = new int[W * W]; wet = new boolean[W * W]; floor = new byte[W * W];
                for (int j = 0; j < W * W; j++) {
                    int wx = x0 - M + j % W, wz = z0 - M + j / W;
                    ColumnPatch q = (wx >> 4) == cx && (wz >> 4) == cz ? p : model.chunk(wx >> 4, wz >> 4);
                    int k = ((wz & 15) << 4) | (wx & 15);
                    gr[j] = q.groundY[k]; wet[j] = q.hasWater(k);
                }
            }
            int li = (i & 15) + M, lj = (i >> 4) + M;
            boolean sandy = isBadlandsFloor(model, li, lj, x0 - M, z0 - M, W, gr, wet, floor, corners);
            if (!sandy) {
                // Up the slope from a floor nearby: at most BADLANDS_CLIMB above it.
                int climb = BADLANDS_CLIMB + (core.util.Noise.simplex(model.seed + 98, x / 24.0, z / 24.0) > 0 ? 1 : 0);
                int R = BADLANDS_CLIMB_R;
                for (int dz = -R; dz <= R && !sandy; dz++) for (int dx = -R; dx <= R && !sandy; dx++) {
                    if (dx * dx + dz * dz > R * R + 1) continue;
                    int a = li + dx, b = lj + dz;
                    if (g - gr[b * W + a] <= climb && isBadlandsFloor(model, a, b, x0 - M, z0 - M, W, gr, wet, floor, corners)) sandy = true;
                }
            }
            if (!sandy) continue;
            int deep = BADLANDS_SAND + (int) (core.util.Hash.unit(core.util.Hash.of(0x52534e44L, x, z)) * 2);
            for (int y = g; y > g - deep; y--) {
                if (!chunk.getBlockState(pos.set(x, y, z)).is(net.minecraft.tags.BlockTags.TERRACOTTA)) break;
                chunk.setBlockState(pos, sand, 0);
            }
            if (chunk.getBlockState(pos.set(x, g - deep, z)).is(net.minecraft.tags.BlockTags.TERRACOTTA)) chunk.setBlockState(pos, sandstone, 0);
        }
    }

    /**
     * A floor for red sand (badlandsFloors): dry, gentle (no neighbour more than
     * BADLANDS_STEP away) and no higher than the ring's mean (blended from the
     * chunk corners) give or take the wobble. Local cell (a, b) of a W-wide
     * grid at (gx0, gz0); answers kept in floor.
     */
    private static boolean isBadlandsFloor(WorldModel model, int a, int b, int gx0, int gz0, int W, int[] gr, boolean[] wet, byte[] floor, java.util.Map<Long, Double> corners) {
        int j = b * W + a;
        if (floor[j] != 0) return floor[j] == 1;
        boolean ok = !wet[j] && a > 0 && b > 0 && a < W - 1 && b < W - 1;
        int g = gr[j];
        for (int k = 0; k < 4 && ok; k++) ok = Math.abs(gr[j + NX[k] + NZ[k] * W] - g) <= BADLANDS_STEP;
        if (ok) {
            int x = gx0 + a, z = gz0 + b, cx0 = x & ~15, cz0 = z & ~15;
            double tx = ((x & 15) + 0.5) / 16, tz = ((z & 15) + 0.5) / 16;
            double mean = (ringMean(model, cx0, cz0, corners) * (1 - tx) + ringMean(model, cx0 + 16, cz0, corners) * tx) * (1 - tz)
                        + (ringMean(model, cx0, cz0 + 16, corners) * (1 - tx) + ringMean(model, cx0 + 16, cz0 + 16, corners) * tx) * tz;
            ok = g <= mean + BADLANDS_WOBBLE * core.util.Noise.simplex(model.seed + 97, x / 48.0, z / 48.0);
        }
        floor[j] = (byte) (ok ? 1 : 2);
        return ok;
    }

    /** Mean ground round block corner (x, z): BADLANDS_RING out, and the near ground (an inner ring 8 out). */
    private static double ringMean(WorldModel model, int x, int z, java.util.Map<Long, Double> cache) {
        long key = ((long) x << 32) ^ (z & 0xFFFFFFFFL);
        Double c = cache.get(key);
        if (c != null) return c;
        double sum = 0; int n = 0;
        for (int ring = 0; ring < 2; ring++) {
            double rad = ring == 0 ? BADLANDS_RING : 8;
            for (int k = 0; k < BADLANDS_RING_N; k++) {
                double an = 2 * Math.PI * (k + 0.5 * ring) / BADLANDS_RING_N;
                int rx = x + (int) Math.round(rad * Math.cos(an)), rz = z + (int) Math.round(rad * Math.sin(an));
                sum += model.chunk(rx >> 4, rz >> 4).groundY[((rz & 15) << 4) | (rx & 15)]; n++;
            }
        }
        cache.put(key, sum / n);
        return sum / n;
    }

    private static final int BADLANDS_RING = 40, BADLANDS_RING_N = 12, BADLANDS_STEP = 1, BADLANDS_SAND = 2;
    /** Red sand climbs this many blocks (or one more, from noise) up a slope from a floor at most BADLANDS_CLIMB_R blocks away. */
    private static final int BADLANDS_CLIMB = 2, BADLANDS_CLIMB_R = 3;
    private static final double BADLANDS_WOBBLE = 3.0;

    /**
     * Volcanic surface (ColumnPatch.rock, from core.terrain.Volcanoes): the top
     * VOLCANIC_DEPTH blocks of a dry column become the volcano's rock, a mix
     * picked per block by a hash of its position (chunk order does not
     * matter). Snow cover stays: a column topped by snow keeps its top. With
     * no soil left, no grass, flowers or trees grow there.
     *   cinders: blackstone, tuff and gravel;  andesite: andesite, tuff, gravel;
     *   basalt: smooth basalt, basalt, blackstone;  tuff: tuff, andesite;
     *   magma: magma blocks over blackstone (an active crater's floor, a
     *       flow's crust);  obsidian: where a flow's front met water.
     * Lava (ColumnPatch.lavaY, core.terrain.LavaFlows) fills the blocks above
     * the ground to its level, at rest (no fluid ticks are scheduled; it is
     * contained anyway), with its column's rock beneath.
     */
    private void volcanicRock(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        int minY = chunk.getMinY(), maxY = chunk.getMaxY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState lava = Blocks.LAVA.defaultBlockState();
        for (int i = 0; i < 256; i++) {
            int code = p.rock[i];
            // Sea floors too (mid-ocean rifts: magma under the water, core.terrain.OceanRifts); not river or lake beds.
            // Also a lava flow's rock spread into a lake or river (ColumnPatch.LAVA_BED, LavaFlows.intoWater).
            // An impact's breccia under a crater lake too (its deepest part is under the water).
            boolean impact = code == ColumnPatch.ROCK_IMPACT;
            if (code == ColumnPatch.ROCK_NONE || (!impact && p.hasWater(i) && (p.flags[i] & ColumnPatch.OCEAN) == 0 && (p.lavaMark[i] & ColumnPatch.LAVA_BED) == 0)) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4), top = p.groundY[i];
            if (impact) { impactRock(model, chunk, p, i, x, z, top, minY, pos); continue; }
            if (p.hasLava(i)) for (int y = top + 1; y <= Math.min(maxY, p.lavaY[i]); y++) chunk.setBlockState(pos.set(x, y, z), RiverWater.lavaAt(p, i, y), 0);
            BlockState surface = chunk.getBlockState(pos.set(x, top, z));
            // Snow cover stays, except on a lava stream's columns (ColumnPatch.noSnow: its lava, crust,
            // cooled tail and burnt margin; the user, 2026-12-04: "if the river starts with lava, make
            // sure even its cooled of remainer has no snow"), where the rock is laid over it.
            boolean snowy = isSnowOrIce(surface);
            if (snowy && !p.noSnow[i]) continue;
            // Burnt ground only over soil (grass, dirt, podzol, moss...): stone, sand and the like stay.
            // Under snow, the block beneath decides.
            BlockState soil = snowy ? chunk.getBlockState(pos.set(x, top - 1, z)) : surface;
            if (code == ColumnPatch.ROCK_ASH && !soil.is(net.minecraft.tags.BlockTags.DIRT) && !(snowy && isSnowOrIce(soil))) {
                if (snowy) chunk.setBlockState(pos.set(x, top, z), soil.isSolidRender() ? soil : Blocks.STONE.defaultBlockState(), 0);
                continue;
            }
            // Down to the lowest neighbour's ground too, so a steep wall's face is the
            // volcano's rock all the way down (the user, 2026-12-04: the magma and
            // blackstone of an active crater "doest go down enough ... I'm seeing stone
            // when the lava isnt as high up": the walls of the crater's shaft over a low
            // lava lake showed stone under their top 3 blocks).
            int low = top;
            for (int k = 0; k < 4; k++) {
                int nx = x + NX[k], nz = z + NZ[k];
                ColumnPatch q = (nx >> 4) == cx && (nz >> 4) == cz ? p : model.chunk(nx >> 4, nz >> 4);
                low = Math.min(low, q.groundY[((nz & 15) << 4) | (nx & 15)]);
            }
            // The rock itself runs 3 to 30 blocks deep, varying slowly from place to place (the
            // user, 2026-12-07: "volcano ground can go further down, right now it stops at 3
            // blocks, let it go up to 30"); burnt ground stays a thin skin.
            int thick = VOLCANIC_DEPTH;
            if (code != ColumnPatch.ROCK_ASH) {
                double t = 0.5 + 0.5 * core.util.Noise.simplex(model.seed + 83, x / VOLCANIC_DEPTH_SIZE, z / VOLCANIC_DEPTH_SIZE);
                thick = VOLCANIC_DEPTH + (int) Math.round((VOLCANIC_DEPTH_MAX - VOLCANIC_DEPTH) * Math.max(0, Math.min(1, t)));
            }
            int depth = Math.min(VOLCANIC_FACE_MAX, Math.max(thick, top - low + 1));
            // Natural ground mixed in, more of it further from the volcano's middle (ColumnPatch.rockMix;
            // the user, 2026-12-13: "make it be mixed, with more natural terrain mixing in as we go farther
            // from the center of a volcano"): blocks left as they were, in patches about VOLCANIC_MIX_SIZE
            // blocks across with single blocks scattered between.
            double mix = p.rockMix[i] / 100.0;
            double patch = mix > 0 ? 0.5 + 0.5 * core.util.Noise.simplex(model.seed + 84, x / VOLCANIC_MIX_SIZE, z / VOLCANIC_MIX_SIZE) : 0;
            for (int d = 0; d < depth && top - d > minY; d++) {
                int y = top - d;
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if ((!s.isSolidRender() && !(p.noSnow[i] && isSnowOrIce(s))) || !s.getFluidState().isEmpty() || s.is(Blocks.BEDROCK)) break;
                if (mix > 0 && 0.55 * patch + 0.45 * core.util.Hash.unit(core.util.Hash.of(0x4D495844L, x, y, z)) < mix) continue;
                double u = core.util.Hash.unit(core.util.Hash.of(0x564F4C43L, x, y, z));
                chunk.setBlockState(pos, volcanicBlock(code, d, u), 0);
            }
            // Magma on a sea floor (the rifts) pulls down, as in vanilla: the water over it is
            // a bubble column (the user, 2026-12-03: "the magma blocks from ocean rifts is not
            // pulling anything downward"; vanilla makes the column only when the magma gets a
            // block update, which blocks placed during generation never get).
            if (p.hasWater(i) && (p.flags[i] & ColumnPatch.OCEAN) != 0 && chunk.getBlockState(pos.set(x, top, z)).is(Blocks.MAGMA_BLOCK)) {
                for (int y = top + 1; y <= Math.min(maxY, p.waterY[i]); y++) {
                    if (!chunk.getBlockState(pos.set(x, y, z)).is(Blocks.WATER)) break;
                    chunk.setBlockState(pos, BUBBLES_DOWN, 0);
                }
            }
        }
    }

    /**
     * Lava under the magma of the ocean rifts (the user, 2026-12-03: "put lava under
     * the magma of ocean rifts"): in every sea-floor column of a rift's floor
     * (ColumnPatch.ROCK_MAGMA, OCEAN), riftLavaRange's blocks under the top block are
     * lava. Contained: the top block stays magma or blackstone (a disk's sand or gravel
     * there becomes magma), the block under the lava is solid, and so is every block
     * beside it, since the range ends under every neighbour's ground; a cave or carver
     * hole there is filled with basalt, in this column and in its neighbours (each
     * chunk mends its own columns, reading its neighbours' ranges from ColumnPatch,
     * so chunk order does not matter). Run after the surface, the carvers and features.
     */
    private static void riftLava(WorldModel model, ChunkAccess chunk) {
        if (!model.settings.plateContinents) return;
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        boolean any = false;
        for (int i = 0; i < 256 && !any; i++) any = p.rock[i] == ColumnPatch.ROCK_MAGMA && (p.flags[i] & ColumnPatch.OCEAN) != 0;
        if (!any) {                                           // a rift may still end at the chunk's edge
            for (int k = 0; k < 16 && !any; k++) {
                any = riftLavaRange(model, x0 - 1, z0 + k) != null || riftLavaRange(model, x0 + 16, z0 + k) != null
                    || riftLavaRange(model, x0 + k, z0 - 1) != null || riftLavaRange(model, x0 + k, z0 + 16) != null;
            }
            if (!any) return;
        }
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState lava = Blocks.LAVA.defaultBlockState(), basalt = Blocks.BASALT.defaultBlockState(), magma = Blocks.MAGMA_BLOCK.defaultBlockState();
        for (int i = 0; i < 256; i++) {
            int x = x0 + (i & 15), z = z0 + (i >> 4);
            int[] own = riftLavaRange(model, x, z);
            if (own != null) {
                BlockState top = chunk.getBlockState(pos.set(x, p.groundY[i], z));
                if (!top.is(Blocks.MAGMA_BLOCK) && !top.is(Blocks.BLACKSTONE)) chunk.setBlockState(pos, magma, 0);
                for (int y = own[0]; y <= own[1]; y++) if (!chunk.getBlockState(pos.set(x, y, z)).is(Blocks.LAVA)) chunk.setBlockState(pos, lava, 0);
                if (!chunk.getBlockState(pos.set(x, own[0] - 1, z)).isSolidRender()) chunk.setBlockState(pos, basalt, 0);
                for (int y = own[1] + 1; y < p.groundY[i]; y++) if (!chunk.getBlockState(pos.set(x, y, z)).isSolidRender()) chunk.setBlockState(pos, basalt, 0);
            }
            for (int k = 0; k < 4; k++) {
                int[] n = riftLavaRange(model, x + NX[k], z + NZ[k]);
                if (n == null) continue;
                for (int y = n[0]; y <= n[1]; y++) {
                    if (own != null && y >= own[0] && y <= own[1]) continue;
                    BlockState s = chunk.getBlockState(pos.set(x, y, z));
                    if (!s.isSolidRender() && !s.is(Blocks.LAVA)) chunk.setBlockState(pos, basalt, 0);
                }
            }
        }
    }

    /**
     * Nothing that burns within FIRE_BREAK blocks of surface lava (sideways, at the
     * lava's level up to 4 above, as the self-check measures): leaves, vines and plants
     * of trees standing past the bare margin (big jungle trees reached in) become air.
     * Lava columns come from ColumnPatch, the neighbours' too, so it works whichever
     * chunk's features were placed last (run on the 3 x 3 after each chunk's).
     */
    private static void lavaFireBreak(WorldModel model, ChunkAccess chunk) {
        if (!model.settings.plateContinents) return;
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4, B = FIRE_BREAK;
        int side = 16 + 2 * B;
        short[] lv = new short[side * side];
        boolean any = false;
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            ColumnPatch q = model.chunk(cx + dx, cz + dz);
            for (int i = 0; i < 256; i++) {
                int lx = (dx << 4) + (i & 15) + B, lz = (dz << 4) + (i >> 4) + B;
                if (lx < 0 || lz < 0 || lx >= side || lz >= side) continue;
                // Dry magma (a stream's crust, a crusted pool, an active crater's floor) burns as lava at its ground.
                boolean magma = !q.hasLava(i) && !q.hasWater(i) && q.rock[i] == ColumnPatch.ROCK_MAGMA;
                lv[lz * side + lx] = q.hasLava(i) ? q.lavaY[i] : magma ? q.groundY[i] : ColumnPatch.NO_WATER;
                if (q.hasLava(i) || magma) any = true;
            }
        }
        if (!any) return;
        ColumnPatch p = model.chunk(cx, cz);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState air = Blocks.AIR.defaultBlockState(), coal = Blocks.COAL_BLOCK.defaultBlockState(), coarse = Blocks.COARSE_DIRT.defaultBlockState();
        for (int i = 0; i < 256; i++) {
            int ix = (i & 15) + B, iz = (i >> 4) + B;
            int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
            // How far the lava burns here (LavaFlows.burnReach: 5 to 10 blocks, torn edge), as the ground's burnt margin.
            double reach = core.terrain.LavaFlows.burnReach(model.seed, x0 + (i & 15), z0 + (i >> 4)), r2 = reach * reach;
            for (int dz = -B; dz <= B; dz++) for (int dx = -B; dx <= B; dx++) {
                if (dx * dx + dz * dz > r2) continue;
                short y = lv[(iz + dz) * side + ix + dx];
                if (y == ColumnPatch.NO_WATER) continue;
                lo = Math.min(lo, y); hi = Math.max(hi, y + 4);
            }
            if (lo > hi) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4), ground = p.groundY[i];
            // Burnt (the user, 2026-12-04: "dont put vegetation 5 meters away from lava rivers,
            // that area should have gravel, coarse dirt and vegetation turned to stalks of coal
            // blocks"): from the lava's level (or the ground's) up past a tall tree's top, logs
            // become coal blocks, leaves and plants go; grassy ground becomes coarse dirt.
            int top = Math.min(chunk.getMaxY(), Math.max(hi, ground + FIRE_TREE));
            for (int y = Math.max(chunk.getMinY(), Math.min(lo, ground)); y <= top; y++) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (s.isAir() || !s.getFluidState().isEmpty()) continue;
                // Mangroves burn away, roots and all (waterlogged roots stay, skipped above): their trunks
                // stand on roots, which as coal stalks were left floating over the mud (the user, 2026-12-19).
                // (Their moss carpets too: they lay on the roots, and were left floating, 2026-12-19.)
                if (s.is(net.minecraft.tags.BlockTags.MANGROVE_LOGS) || s.is(Blocks.MANGROVE_ROOTS) || s.is(Blocks.MOSS_CARPET) || s.is(Blocks.PALE_MOSS_CARPET))
                    chunk.setBlockState(pos, air, 0);
                else if (s.is(net.minecraft.tags.BlockTags.LOGS)) chunk.setBlockState(pos, coal, 0);
                else if (s.ignitedByLava() || s.is(net.minecraft.tags.BlockTags.LEAVES) || s.is(net.minecraft.tags.BlockTags.FLOWERS)
                    || s.is(net.minecraft.tags.BlockTags.SAPLINGS) || s.canBeReplaced()) chunk.setBlockState(pos, air, 0);
                else if (y >= ground - 1 && (s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.PODZOL) || s.is(Blocks.MYCELIUM) || s.is(Blocks.MOSS_BLOCK)
                    || s.is(Blocks.DIRT) || s.is(Blocks.ROOTED_DIRT) || s.is(Blocks.DIRT_PATH))) chunk.setBlockState(pos, coarse, 0);
            }
        }
    }

    /** No plants within FIRE_BREAK blocks of lava; trees there are coal (lavaFireBreak) up to FIRE_TREE over the ground. */
    static final int FIRE_BREAK = core.terrain.LavaFlows.BURN_MAX, FIRE_TREE = 40;

    /**
     * No bamboo on active volcanoes (the user, 2026-12-04: "no bamboo on active
     * volcanoes"): bamboo and its shoots on columns of an active volcano's
     * edifice (WorldModel.activeVolcanoColumns) become air, after the features of
     * every chunk round them (run on the 3 x 3, as lavaFireBreak).
     */
    private static void noBambooOnActiveVolcanoes(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z;
        boolean[] on = model.activeVolcanoColumns(cx, cz);
        if (on == null) return;
        ColumnPatch p = model.chunk(cx, cz);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState air = Blocks.AIR.defaultBlockState();
        int maxY = chunk.getMaxY();
        for (int i = 0; i < 256; i++) {
            if (!on[i]) continue;
            int x = (cx << 4) + (i & 15), z = (cz << 4) + (i >> 4);
            // From a little under the ground (a stalk may stand in a dip) up while there is bamboo.
            boolean seen = false;
            for (int y = Math.max(chunk.getMinY(), p.groundY[i] - 4); y <= maxY; y++) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (s.is(Blocks.BAMBOO) || s.is(Blocks.BAMBOO_SAPLING)) { chunk.setBlockState(pos, air, 0); seen = true; }
                else if (seen || y > p.groundY[i] + 24) break;           // past the stalk's top
            }
        }
    }

    /** Blocks of lava under the rift floor at (x, z): {lowest, highest} y, or null (riftLava). */
    public static int[] riftLavaRange(WorldModel model, int x, int z) {
        ColumnPatch p = model.chunk(x >> 4, z >> 4);
        int i = ((z & 15) << 4) | (x & 15);
        if (p.rock[i] != ColumnPatch.ROCK_MAGMA || (p.flags[i] & ColumnPatch.OCEAN) == 0 || !p.hasWater(i)) return null;
        int g = p.groundY[i], top = g - 1;
        for (int k = 0; k < 4; k++) {
            int nx = x + NX[k], nz = z + NZ[k];
            ColumnPatch q = (nx >> 4) == (x >> 4) && (nz >> 4) == (z >> 4) ? p : model.chunk(nx >> 4, nz >> 4);
            top = Math.min(top, q.groundY[((nz & 15) << 4) | (nx & 15)] - 1);
        }
        int bottom = g - RIFT_LAVA_DEPTH;
        return top >= bottom ? new int[] {bottom, top} : null;
    }

    /** Lava under a rift's floor reaches this many blocks below its top block. */
    static final int RIFT_LAVA_DEPTH = 3;

    private static final BlockState BUBBLES_DOWN = Blocks.BUBBLE_COLUMN.defaultBlockState()
        .setValue(net.minecraft.world.level.block.BubbleColumnBlock.DRAG_DOWN, true);

    /**
     * An impact's breccia in column i (ColumnPatch.rockSkip, rockReach; core.terrain.
     * Volcanoes.Volcano.impactBand; the user, 2026-12-05: "a colum can be a mix"): the
     * ground the crater's age gave back stays on top, soil, plants and snow with it; under
     * it the breccia, down to the reach (deepest where the meteorite struck), and on a steep
     * wall's face down to the lowest neighbour's ground as volcanicRock does. A bare
     * column (nothing given back) keeps a snow cover on its top block.
     */
    private static void impactRock(WorldModel model, ChunkAccess chunk, ColumnPatch p, int i, int x, int z, int top, int minY, BlockPos.MutableBlockPos pos) {
        int skip = p.rockSkip[i], reach = p.rockReach[i];
        if (reach <= skip) return;
        if (skip == 0 && isSnowOrIce(chunk.getBlockState(pos.set(x, top, z)))) skip = 1;
        int cx = chunk.getPos().x, cz = chunk.getPos().z, low = top;
        for (int k = 0; k < 4; k++) {
            int nx = x + NX[k], nz = z + NZ[k];
            ColumnPatch q = (nx >> 4) == cx && (nz >> 4) == cz ? p : model.chunk(nx >> 4, nz >> 4);
            low = Math.min(low, q.groundY[((nz & 15) << 4) | (nx & 15)]);
        }
        int depth = Math.max(reach, Math.min(VOLCANIC_FACE_MAX, top - low + 1));
        for (int d = skip; d < depth && top - d > minY; d++) {
            int y = top - d;
            BlockState s = chunk.getBlockState(pos.set(x, y, z));
            if (!s.isSolidRender() || !s.getFluidState().isEmpty() || s.is(Blocks.BEDROCK)) break;
            double u = core.util.Hash.unit(core.util.Hash.of(0x564F4C43L, x, y, z));
            chunk.setBlockState(pos, volcanicBlock(ColumnPatch.ROCK_IMPACT, d, u), 0);
        }
    }

    private static final int VOLCANIC_DEPTH = 3, VOLCANIC_DEPTH_MAX = 30;
    /** How far (blocks) the volcanic rock's depth takes to change. */
    private static final double VOLCANIC_DEPTH_SIZE = 40;
    /** How big (blocks) the patches of natural ground in a volcano's rock are (ColumnPatch.rockMix). */
    private static final double VOLCANIC_MIX_SIZE = 5;
    /** A wall's face is painted at most this far down (volcanicRock). */
    private static final int VOLCANIC_FACE_MAX = 64;

    /**
     * Lava conduits under active craters (ColumnPatch.pipe, core.terrain.LavaFlows;
     * the user, 2026-12-03: "make the lava from volcanoes go as deep as bedrock"):
     * PIPE_LAVA columns are lava from the bedrock up to their lava level, PIPE_WALL
     * columns round them basalt, blackstone and magma from the bedrock up to under
     * their ground, so no cave, ore or feature opens onto the lava. Bedrock stays.
     * Run after the surface, again after the carvers and after features (3 x 3), as
     * the water is; it only depends on the chunk's own ColumnPatch.
     */
    private static void lavaPipes(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        int minY = chunk.getMinY(), maxY = chunk.getMaxY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState lava = Blocks.LAVA.defaultBlockState();
        for (int i = 0; i < 256; i++) {
            if (p.pipe[i] == ColumnPatch.PIPE_NONE) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4);
            boolean isLava = p.pipe[i] == ColumnPatch.PIPE_LAVA && p.hasLava(i);
            int top = Math.min(maxY, isLava ? p.lavaY[i] : p.groundY[i] - 1);
            for (int y = minY + 1; y <= top; y++) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (s.is(Blocks.BEDROCK)) continue;
                BlockState want;
                if (isLava) want = lava;
                else {
                    double u = core.util.Hash.unit(core.util.Hash.of(0x50495045L, x, y, z));
                    want = (u < 0.45 ? Blocks.BLACKSTONE : u < 0.85 ? Blocks.BASALT : Blocks.MAGMA_BLOCK).defaultBlockState();
                    if (s.is(Blocks.BLACKSTONE) || s.is(Blocks.BASALT) || s.is(Blocks.MAGMA_BLOCK)) continue;
                }
                if (s != want) chunk.setBlockState(pos, want, 0);
            }
        }
    }

    /**
     * Lava tunnels from flank vents to the crater's conduit (ColumnPatch.tunLo,
     * core.terrain.LavaFlows.tunnel): lava from tunLo to tunHi, and round it
     * (under it, over it, and beside it at the neighbours' tunnel heights, the
     * neighbours read from ColumnPatch across chunk borders) anything not solid
     * under the ground becomes basalt, so no cave opens onto it. Run after
     * lavaPipes wherever that runs (a conduit's wall would cover the tunnel).
     */
    private static void lavaTunnels(WorldModel model, ChunkAccess chunk) {
        if (!model.settings.plateContinents) return;
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        boolean any = false;
        for (int dz = -1; dz <= 1 && !any; dz++) for (int dx = -1; dx <= 1 && !any; dx++) {   // a tunnel may pass just beside the chunk
            ColumnPatch q = dx == 0 && dz == 0 ? p : model.chunk(cx + dx, cz + dz);
            for (int i = 0; i < 256 && !any; i++) any = q.hasTunnel(i);
        }
        if (!any) return;
        int minY = chunk.getMinY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState lava = Blocks.LAVA.defaultBlockState();
        for (int i = 0; i < 256; i++) {
            short[] own = p.tunnelSpans(i);
            if (own == null) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4);
            for (int j = 0; j < own.length; j += 2) {
                if (own[j] == ColumnPatch.NO_WATER) continue;
                for (int y = Math.max(minY + 1, own[j]); y <= own[j + 1]; y++) {
                    BlockState s = chunk.getBlockState(pos.set(x, y, z));
                    if (!s.is(Blocks.BEDROCK) && !s.is(Blocks.LAVA)) chunk.setBlockState(pos, lava, 0);
                }
            }
        }
        // Walls (the user, 2026-12-04: "the tunnels should also have walls made of basalt,
        // blackstone and magamblocks"): every block within TUNNEL_WALL of a tunnel's or
        // chamber's lava (its own column: under and over it; columns round: from the
        // nearest's lowest - 1 to highest + 1), under the ground and not lava, is basalt,
        // blackstone or magma, as the conduit's wall; caves there are closed too.
        int W = TUNNEL_WALL;
        for (int i = 0; i < 256; i++) {
            int x = x0 + (i & 15), z = z0 + (i >> 4), ground = p.groundY[i];
            if (p.pipe[i] == ColumnPatch.PIPE_LAVA && p.hasLava(i)) continue;
            for (int dz = -W; dz <= W; dz++) for (int dx = -W; dx <= W; dx++) {
                int d2 = dx * dx + dz * dz;
                if (d2 > W * W + 1) continue;
                short[] n = dx == 0 && dz == 0 ? p.tunnelSpans(i) : tunnelAt(model, x + dx, z + dz);
                if (n == null) continue;
                int grow = d2 == 0 ? W : 1;
                for (int j = 0; j < n.length; j += 2) {
                    if (n[j] == ColumnPatch.NO_WATER) continue;
                    int lo = n[j] - grow, hi = n[j + 1] + grow;
                    for (int y = Math.max(minY + 1, lo); y <= Math.min(hi, ground); y++) {
                        if (p.inTunnel(i, y)) continue;
                        BlockState s = chunk.getBlockState(pos.set(x, y, z));
                        if (s.is(Blocks.LAVA) || s.is(Blocks.BEDROCK) || s.is(Blocks.BASALT) || s.is(Blocks.BLACKSTONE) || s.is(Blocks.MAGMA_BLOCK)) continue;
                        if (y == ground) {                       // the ground's own block: only closed if open
                            if (!s.isSolidRender()) chunk.setBlockState(pos, Blocks.BASALT.defaultBlockState(), 0);
                            continue;
                        }
                        double u = core.util.Hash.unit(core.util.Hash.of(0x54554E4CL, x, y, z));
                        chunk.setBlockState(pos, (u < 0.45 ? Blocks.BLACKSTONE : u < 0.85 ? Blocks.BASALT : Blocks.MAGMA_BLOCK).defaultBlockState(), 0);
                    }
                }
            }
        }
    }

    /** Tunnel and chamber walls: this many blocks of volcanic rock round their lava (lavaTunnels). */
    static final int TUNNEL_WALL = 2;

    /** The tunnel's {lowest, highest} lava y in column (x, z), or null (lavaTunnels). */
    public static short[] tunnelAt(WorldModel model, int x, int z) {
        ColumnPatch p = model.chunk(x >> 4, z >> 4);
        int i = ((z & 15) << 4) | (x & 15);
        return p.tunnelSpans(i);
    }

    private static BlockState volcanicBlock(int code, int depth, double u) {
        return switch (code) {
            case ColumnPatch.ROCK_CINDER -> (u < 0.45 ? Blocks.BLACKSTONE : u < 0.75 ? Blocks.TUFF : Blocks.GRAVEL).defaultBlockState();
            case ColumnPatch.ROCK_ANDESITE -> (u < 0.5 ? Blocks.ANDESITE : u < 0.75 ? Blocks.TUFF : Blocks.GRAVEL).defaultBlockState();
            case ColumnPatch.ROCK_BASALT -> (u < 0.45 ? Blocks.SMOOTH_BASALT : u < 0.8 ? Blocks.BASALT : Blocks.BLACKSTONE).defaultBlockState();
            case ColumnPatch.ROCK_TUFF -> (u < 0.7 ? Blocks.TUFF : Blocks.ANDESITE).defaultBlockState();
            case ColumnPatch.ROCK_OBSIDIAN -> (depth == 0 || u < 0.5 ? Blocks.OBSIDIAN : Blocks.BLACKSTONE).defaultBlockState();
            // Burnt ground round lava streams; gravel only on top, where coarse dirt holds it up.
            case ColumnPatch.ROCK_ASH -> (depth == 0 && u < 0.45 ? Blocks.GRAVEL : Blocks.COARSE_DIRT).defaultBlockState();
            // An impact's breccia: shattered rock of every kind, gravel on top, now and then impact glass.
            case ColumnPatch.ROCK_IMPACT -> (depth == 0 && u < 0.2 ? Blocks.GRAVEL : u < 0.4 ? Blocks.TUFF : u < 0.62 ? Blocks.COBBLED_DEEPSLATE
                : u < 0.8 ? Blocks.COBBLESTONE : u < 0.96 ? Blocks.DEEPSLATE : Blocks.OBSIDIAN).defaultBlockState();
            default -> (depth == 0 && u < 0.7 ? Blocks.MAGMA_BLOCK : Blocks.BLACKSTONE).defaultBlockState();
        };
    }

    private static boolean isLooseSand(BlockState s) {
        return s.is(Blocks.SAND) || s.is(Blocks.RED_SAND);
    }

    private static final int[] NX = {1, -1, 0, 0}, NZ = {0, 0, 1, -1};

    /**
     * Soil down the walls rivers cut. The surface rules give every column a few
     * blocks of soil under its top (dirt under grass, sandstone under sand
     * ...), then stone. Where a river cut a narrow, steep valley (small carve
     * size, RiverRasterizer.valleyHeight) a column stands many blocks above
     * its neighbour, and the side it shows is mostly that stone. Here the
     * column's own soil block (the one under its top) replaces the default
     * stone down that side, to just above the neighbour's ground or water:
     * the ground comes down with the cut. Only walls of river-carved ground
     * (the column or the lower neighbour is ColumnPatch.CARVED): natural
     * cliffs keep their rock, and so do columns whose surface is stone
     * (rocky biomes). Neighbours come from ColumnPatch, never from other
     * chunks' blocks, so the result does not depend on chunk order.
     */
    private void soilCarvedWalls(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        BlockState stone = generatorSettings().value().defaultBlock();
        int minY = chunk.getMinY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            if (p.hasWater(i)) continue;                     // river and lake beds keep what they have
            // Coastal cliffs keep their rock (the coast guard: within reach of the
            // sea): soil hung down the walls of waterfall coves in dirt stripes.
            if (p.coastGuardY[i] <= p.groundY[i]) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4), top = p.groundY[i];
            boolean carved = (p.flags[i] & ColumnPatch.CARVED) != 0;
            int low = Integer.MAX_VALUE;                     // lowest floor of a neighbour this column's side faces
            for (int k = 0; k < 4; k++) {
                int nx = x + NX[k], nz = z + NZ[k];
                ColumnPatch q = (nx >> 4) == cx && (nz >> 4) == cz ? p : model.chunk(nx >> 4, nz >> 4);
                int j = ((nz & 15) << 4) | (nx & 15);
                if (!carved && (q.flags[j] & ColumnPatch.CARVED) == 0) continue;
                low = Math.min(low, q.hasWater(j) ? Math.max(q.waterY[j], q.groundY[j]) : q.groundY[j]);
            }
            if (low >= top - 2) continue;                    // a step the soil already covers
            BlockState soil = chunk.getBlockState(pos.set(x, top - 1, z));
            if (!soil.isSolidRender() || !soil.getFluidState().isEmpty() || soil.is(stone.getBlock())
                || soil.is(Blocks.DEEPSLATE) || soil.is(Blocks.POWDER_SNOW)) continue;   // rocky surface, or nothing safe to spread
            for (int y = top - 2; y > Math.max(low, minY); y--) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (s.is(stone.getBlock()) || s.is(Blocks.DEEPSLATE)) chunk.setBlockState(pos, soil);
            }
        }
    }

    @Override
    public void applyCarvers(WorldGenRegion region, long seed, RandomState randomState, BiomeManager biomeManager, StructureManager structureManager, ChunkAccess chunk) {
        super.applyCarvers(region, seed, randomState, biomeManager, structureManager, chunk);
        WorldModel model = modelOf(randomState);
        if (model != null) {
            repairSeals(model, chunk);
            placeWater(model, chunk);
            lavaPipes(model, chunk);
            lavaTunnels(model, chunk);
            riftLava(model, chunk);
        }
    }

    /**
     * Features run after carvers and can still cut into a river (dungeon
     * rooms and geodes are hollow). After this chunk's features are placed,
     * seals and water are restored in every chunk those features could have
     * written to (this one and its 8 neighbours). Each decoration therefore
     * leaves its whole 3 x 3 intact, so the end result does not depend on the
     * order chunks are decorated in.
     *
     * Chunks touched by a structure are left alone: structure pieces
     * (mineshaft corridors, village houses) are placed in this same step and
     * must win over river banks, as they do in vanilla.
     */
    @Override
    public void applyBiomeDecoration(WorldGenLevel level, ChunkAccess chunk, StructureManager structureManager) {
        VillageBridges.DECORATING.set(structureManager);
        try {
            super.applyBiomeDecoration(level, chunk, structureManager);
        } finally {
            VillageBridges.DECORATING.remove();
        }
        if (!(level instanceof WorldGenRegion region)) return;
        WorldModel model = modelOf(region.getLevel().getChunkSource().randomState());
        if (model == null) return;
        int cx = chunk.getPos().x, cz = chunk.getPos().z;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (!region.hasChunk(cx + dx, cz + dz)) continue;
                ChunkAccess c = region.getChunk(cx + dx, cz + dz);
                if (!hasStructures(c)) {
                    repairSeals(model, c);
                    placeWater(model, c);
                }
                // Last, even under structures: no cave, ore or seal repair (which took the
                // conduit's lava for a hole in an old crater lake's bed) may close or open it.
                lavaPipes(model, c);
                lavaTunnels(model, c);
                riftLava(model, c);
                lavaFireBreak(model, c);
                noBambooOnActiveVolcanoes(model, c);
            }
        }
        // (Village streets in rivers: VillageBridges, run as the village is
        // placed, before the trees and flowers; here, after them, flowers and
        // trees were left standing on the street's grass over the water.)
        // (Trees by the villages' bridges are never placed: TreeFeatureMixin.)
        freezeFlowingTops(region, model, chunk);
        if (model.settings.solidPowderSnow) solidPowderSnow(model, chunk);
        driftSnow(region, model, chunk);
        if (model.settings.rockySteepSlopes) bareSteepSlopes(model, region, chunk);
        if (model.settings.newBridges) VillageBridges.bridgeSnow(model, chunk);   // most snow off the new bridges
        lavaSnowOff(model, chunk);
        volcanoSnowOff(model, chunk);
        impactOres(model, chunk);
        charredTrees(region, model, chunk);
        if (model.settings.glaciers) glacierIce(model, chunk);
    }

    /**
     * No snow on lava streams (ColumnPatch.noSnow; the user, 2026-12-04: "im
     * seeing snow where the lava/magma/basalt rivers flow ... if the river starts
     * with lava, make sure even its cooled of remainer has no snow"): after the
     * features, the snow drift and the steep slopes, snow layers, snow blocks,
     * powder snow and ice over a marked column's ground become air, any in its
     * top blocks the volcanic rock under them (basalt where there is none), and
     * the top block loses its snowy look. Only this chunk's columns: snow is
     * laid by each chunk's own decoration.
     */
    private static void lavaSnowOff(WorldModel model, ChunkAccess chunk) {
        if (!model.settings.plateContinents) return;
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        boolean any = false;
        for (int i = 0; i < 256 && !any; i++) any = p.noSnow[i];
        if (!any) return;
        int minY = chunk.getMinY(), maxY = chunk.getMaxY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState air = Blocks.AIR.defaultBlockState();
        var SNOWY = net.minecraft.world.level.block.state.properties.BlockStateProperties.SNOWY;
        for (int i = 0; i < 256; i++) {
            if (!p.noSnow[i]) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4), g = p.groundY[i];
            int floor = Math.max(minY + 1, g - VOLCANIC_DEPTH + 1);
            for (int y = Math.min(maxY, g + LAVA_SNOW_ABOVE); y >= floor; y--) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (!s.is(Blocks.SNOW) && !isSnowOrIce(s)) continue;
                if (y > g || s.is(Blocks.SNOW)) chunk.setBlockState(pos, air, 0);
                else {
                    int code = p.rock[i];
                    double u = core.util.Hash.unit(core.util.Hash.of(0x564F4C43L, x, y, z));
                    chunk.setBlockState(pos, code == ColumnPatch.ROCK_NONE ? Blocks.BASALT.defaultBlockState() : code == ColumnPatch.ROCK_ASH ? Blocks.COARSE_DIRT.defaultBlockState()
                        : volcanicBlock(code, g - y, u), 0);
                }
            }
            // The top block's snowy look (grass, podzol and mycelium under snow).
            for (int y = Math.min(maxY, g + LAVA_SNOW_ABOVE); y >= floor; y--) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (s.isAir()) continue;
                if (s.hasProperty(SNOWY) && s.getValue(SNOWY)) chunk.setBlockState(pos, s.setValue(SNOWY, false), 0);
                break;
            }
        }
    }

    /**
     * No snow anywhere on an active volcano (WorldModel.activeVolcanoColumns; the
     * user, 2026-12-05: "on active volcanoes, wherever there are cave entrances, some
     * snow remains"): the cone's biomes are warmed (WorldModel.volcanoHeat), but snow
     * still lay inside cave mouths, under the surface the warming and lavaSnowOff look
     * at. In every column of the edifice, from LAVA_SNOW_ABOVE over the ground down to
     * VOLCANO_SNOW_DEPTH under it: snow layers and snow over the ground become air,
     * snow blocks and powder snow under it the column's volcanic rock (stone where it
     * has none), and a top block loses its snowy look. Only this chunk's columns.
     */
    private static void volcanoSnowOff(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        boolean[] on = model.activeVolcanoColumns(cx, cz);
        if (on == null) return;
        ColumnPatch p = model.chunk(cx, cz);
        int minY = chunk.getMinY(), maxY = chunk.getMaxY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState air = Blocks.AIR.defaultBlockState();
        var SNOWY = net.minecraft.world.level.block.state.properties.BlockStateProperties.SNOWY;
        for (int i = 0; i < 256; i++) {
            if (!on[i]) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4), g = p.groundY[i];
            for (int y = Math.min(maxY, g + LAVA_SNOW_ABOVE); y >= Math.max(minY + 1, g - VOLCANO_SNOW_DEPTH); y--) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (s.is(Blocks.SNOW) || (y > g && isSnowOrIce(s) && !s.is(Blocks.ICE))) { chunk.setBlockState(pos, air, 0); continue; }
                if (s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.POWDER_SNOW)) {
                    int code = p.rock[i];
                    double u = core.util.Hash.unit(core.util.Hash.of(0x564F4C43L, x, y, z));
                    chunk.setBlockState(pos, code == ColumnPatch.ROCK_NONE || code == ColumnPatch.ROCK_ASH ? Blocks.STONE.defaultBlockState() : volcanicBlock(code, Math.max(0, g - y), u), 0);
                    continue;
                }
                if (s.hasProperty(SNOWY) && s.getValue(SNOWY)) chunk.setBlockState(pos, s.setValue(SNOWY, false), 0);
            }
        }
    }

    /**
     * The metal a meteorite left (core.terrain.Volcanoes.IMPACT; the user, 2026-12-05:
     * impacts "can spread differing metal compositions (you can come up with a realistic
     * distribution of those)"). Under a crater's floor, out to ORE_R of its radius, a lens
     * from the ground down to 4 + 0.12 x the radius (at most ORE_DEPTH), thinning to its
     * edge, where rock (stone, deepslate, the breccia) becomes ore at a density and in a
     * mix by the meteorite:
     *   stony (ordinary chondrite, its iron-nickel grains): sparse iron, some copper, a little gold;
     *   carbonaceous: coal, some iron, a rare diamond;
     *   achondrite (melted rock, little metal): the sparsest, iron and copper;
     *   iron: dense iron with blocks of raw iron, gold, copper;
     *   stony-iron: iron, raw iron, copper, gold.
     * Large craters (radius IMPACT_SULFIDE_R and up) melted the crust into a sheet whose
     * bottom holds copper, iron and gold (as at Sudbury), and shocked a few diamonds out of
     * it (as at Popigai), whatever the meteorite. Small fresh iron craters still hold
     * fragments of the meteorite: raw iron blocks at the bottom of the bowl. Deepslate ores
     * in deepslate and under y 0. Only this chunk's columns, after the features; hashed per
     * block, so chunk order does not matter.
     */
    private static void impactOres(WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        java.util.List<double[]> imps = model.impactsNear(cx, cz);
        if (imps.isEmpty()) return;
        ColumnPatch p = model.chunk(cx, cz);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int minY = chunk.getMinY();
        for (double[] im : imps) {
            double R = im[2], age = im[4];
            int metal = (int) im[3];
            long seed = core.util.Hash.of(0x4D45544CL, (long) Math.floor(im[0]), (long) Math.floor(im[1]));
            double lens = Math.min(ORE_DEPTH, 4 + 0.12 * R);
            double density = switch (metal) {
                case core.terrain.Volcanoes.METAL_CARBON -> 0.02;
                case core.terrain.Volcanoes.METAL_ACHONDRITE -> 0.006;
                case core.terrain.Volcanoes.METAL_IRON -> 0.04;
                case core.terrain.Volcanoes.METAL_STONY_IRON -> 0.03;
                default -> 0.012;
            };
            boolean sulfide = R >= IMPACT_SULFIDE_R, fragments = (metal == core.terrain.Volcanoes.METAL_IRON || metal == core.terrain.Volcanoes.METAL_STONY_IRON) && im[5] == 0 && age < 0.5;
            for (int i = 0; i < 256; i++) {
                int x = x0 + (i & 15), z = z0 + (i >> 4);
                double r = Math.hypot(x + 0.5 - im[0], z + 0.5 - im[1]) / R;
                int g = p.groundY[i];
                // A few at the surface, in the crater and on its rim, so players see the metal is there
                // (the user, 2026-12-05: "u can put some of the ore in the surface, like, at 10% rate of
                // how many they appear underground near craters"): SURFACE_ORE of the lens's density.
                if (r < SURFACE_ORE_R && !p.hasWater(i) && !p.hasLava(i)) {
                    double us = core.util.Hash.unit(core.util.Hash.of(seed + 2, x, g, z));
                    BlockState s = chunk.getBlockState(pos.set(x, g, z));
                    if (us < SURFACE_ORE * density && s.isSolidRender() && s.getFluidState().isEmpty() && !s.is(Blocks.BEDROCK))
                        chunk.setBlockState(pos, impactOre(metal, core.util.Hash.unit(core.util.Hash.mix(core.util.Hash.of(seed + 3, x, g, z))), g < 0 || s.is(Blocks.DEEPSLATE)), 0);
                }
                if (r >= ORE_R) continue;
                int thick = (int) Math.round(lens * (1 - (r / ORE_R) * (r / ORE_R)));
                int top = g - 1;                                          // (the surface: above)
                for (int y = top; y >= Math.max(minY + 1, g - 1 - thick); y--) {
                    BlockState s = chunk.getBlockState(pos.set(x, y, z));
                    if (!s.is(net.minecraft.tags.BlockTags.BASE_STONE_OVERWORLD) && !s.is(Blocks.COBBLED_DEEPSLATE) && !s.is(Blocks.COBBLESTONE)) continue;
                    double u = core.util.Hash.unit(core.util.Hash.of(seed, x, y, z));
                    boolean deep = y < 0 || s.is(Blocks.DEEPSLATE) || s.is(Blocks.COBBLED_DEEPSLATE);
                    double v = core.util.Hash.unit(core.util.Hash.mix(core.util.Hash.of(seed + 1, x, y, z)));
                    BlockState ore = null;
                    if (fragments && r < 0.18 && y >= g - 4 && u < 0.3) ore = Blocks.RAW_IRON_BLOCK.defaultBlockState();
                    else if (sulfide && y < g - 1 - thick * 0.6 && u < 0.03) ore = (v < 0.45 ? (deep ? Blocks.DEEPSLATE_COPPER_ORE : Blocks.COPPER_ORE) : v < 0.82 ? (deep ? Blocks.DEEPSLATE_IRON_ORE : Blocks.IRON_ORE) : (deep ? Blocks.DEEPSLATE_GOLD_ORE : Blocks.GOLD_ORE)).defaultBlockState();
                    else if (sulfide && u > 1 - IMPACT_DIAMONDS) ore = (deep ? Blocks.DEEPSLATE_DIAMOND_ORE : Blocks.DIAMOND_ORE).defaultBlockState();
                    else if (u < density) ore = impactOre(metal, v, deep);
                    if (ore != null) chunk.setBlockState(pos, ore, 0);
                }
            }
        }
    }

    /** The ore a meteorite of kind metal leaves (impactOres), by v in 0 .. 1. */
    private static BlockState impactOre(int metal, double v, boolean deep) {
        Block iron = deep ? Blocks.DEEPSLATE_IRON_ORE : Blocks.IRON_ORE, copper = deep ? Blocks.DEEPSLATE_COPPER_ORE : Blocks.COPPER_ORE;
        Block gold = deep ? Blocks.DEEPSLATE_GOLD_ORE : Blocks.GOLD_ORE, coal = deep ? Blocks.DEEPSLATE_COAL_ORE : Blocks.COAL_ORE;
        Block diamond = deep ? Blocks.DEEPSLATE_DIAMOND_ORE : Blocks.DIAMOND_ORE;
        Block b = switch (metal) {
            case core.terrain.Volcanoes.METAL_CARBON -> v < 0.72 ? coal : v < 0.98 ? iron : diamond;
            case core.terrain.Volcanoes.METAL_ACHONDRITE -> v < 0.55 ? iron : v < 0.95 ? copper : gold;
            case core.terrain.Volcanoes.METAL_IRON -> v < 0.80 ? iron : v < 0.88 ? Blocks.RAW_IRON_BLOCK : v < 0.96 ? gold : copper;
            case core.terrain.Volcanoes.METAL_STONY_IRON -> v < 0.75 ? iron : v < 0.80 ? Blocks.RAW_IRON_BLOCK : v < 0.88 ? gold : copper;
            default -> v < 0.85 ? iron : v < 0.95 ? copper : gold;
        };
        return b.defaultBlockState();
    }

    /** impactOres: the ore lens reaches this share of the crater's radius, at most this deep; craters this wide (radius, blocks) and up have the melt sheet's ores; share of its blocks that are diamond. */
    /** impactOres: surface ore within this many radii, at this share of the lens's density. */
    static final double SURFACE_ORE_R = 1.15, SURFACE_ORE = 0.1;
    static final double ORE_R = 0.8, ORE_DEPTH = 36, IMPACT_SULFIDE_R = 300, IMPACT_DIAMONDS = 0.0002;

    /** volcanoSnowOff looks this many blocks under an active volcano's ground (its cave mouths). */
    static final int VOLCANO_SNOW_DEPTH = 40;

    /**
     * Burnt trees still standing in a lava stream's cooled tail (ColumnPatch.CHAR_TREES;
     * the user, 2026-12-05: "on the last/basalt layer of lava rivers, keep trees inside
     * it as coal blocks indicating they have been burned by the incoming lava but not
     * fallen yet"). Nothing grows on the basalt, so the trunks are placed here: one
     * spot per CHAR_CELL x CHAR_CELL blocks (hashed, so chunk order does not matter),
     * kept with a chance by how wooded the biome is (jungles and forests most, plains
     * few, none in deserts, badlands, beaches and snow), a stalk of coal blocks
     * CHAR_MIN .. CHAR_MAX tall (taller in jungles) on the basalt, sometimes with a
     * stub of a branch. Only this chunk's columns.
     */
    private static void charredTrees(WorldGenRegion region, WorldModel model, ChunkAccess chunk) {
        if (!model.settings.plateContinents) return;
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        ColumnPatch p = model.chunk(cx, cz);
        boolean any = false;
        for (int i = 0; i < 256 && !any; i++) any = (p.lavaMark[i] & ColumnPatch.CHAR_TREES) != 0;
        if (!any) return;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState coal = Blocks.COAL_BLOCK.defaultBlockState();
        int maxY = chunk.getMaxY();
        for (int i = 0; i < 256; i++) {
            if ((p.lavaMark[i] & ColumnPatch.CHAR_TREES) == 0 || p.hasWater(i) || p.hasLava(i)) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4);
            int gx = Math.floorDiv(x, CHAR_CELL), gz = Math.floorDiv(z, CHAR_CELL);
            long h = core.util.Hash.of(0x43484152L, gx, gz);
            // this cell's one spot
            if (Math.floorMod(x, CHAR_CELL) != (int) (core.util.Hash.unit(h) * CHAR_CELL) || Math.floorMod(z, CHAR_CELL) != (int) (core.util.Hash.unit(core.util.Hash.mix(h)) * CHAR_CELL)) continue;
            int g = p.groundY[i];
            var biome = region.getBiome(pos.set(x, g + 1, z));
            double share = biome.is(net.minecraft.tags.BiomeTags.IS_JUNGLE) ? 0.9 : biome.is(net.minecraft.tags.BiomeTags.IS_FOREST) || biome.is(net.minecraft.tags.BiomeTags.IS_TAIGA) ? 0.75
                : biome.is(net.minecraft.tags.BiomeTags.IS_SAVANNA) ? 0.3 : biome.is(net.minecraft.tags.BiomeTags.IS_BADLANDS) || biome.is(net.minecraft.tags.BiomeTags.IS_BEACH)
                || biome.is(net.minecraft.world.level.biome.Biomes.DESERT) || biome.is(net.minecraft.world.level.biome.Biomes.MANGROVE_SWAMP)
                || !biome.value().warmEnoughToRain(pos, model.settings.seaLevel) ? 0 : 0.12;
            // Fewer stand where it burned hottest: up to CHAR_HEAT_THIN of them gone (the user: "the closer to the lava section / middle flow of the basalt section, remove some trees, up to 70% of them").
            double heat = ColumnPatch.charHeat(p.lavaMark[i]) / 7.0;
            if (core.util.Hash.unit(core.util.Hash.mix(h + 1)) >= share * (1 - CHAR_HEAT_THIN * heat)) continue;
            if (!chunk.getBlockState(pos.set(x, g, z)).isSolidRender()) continue;
            int tall = CHAR_MIN + (int) (core.util.Hash.unit(core.util.Hash.mix(h + 2)) * (CHAR_MAX - CHAR_MIN + 1)) + (biome.is(net.minecraft.tags.BiomeTags.IS_JUNGLE) ? 3 : 0);
            // Burnt hotter or longer (near where the lava ended, along the flow's middle): shorter,
            // down to stumps 1-2 tall (ColumnPatch.charHeat).
            tall = Math.max(1, (int) Math.round(tall * (1 - CHAR_HEAT_CUT * heat)));
            int top = Math.min(maxY, g + tall);
            for (int y = g + 1; y <= top; y++) {
                if (!chunk.getBlockState(pos.set(x, y, z)).isAir()) { top = y - 1; break; }
                chunk.setBlockState(pos, coal, 0);
            }
            // a stub of a branch, in this chunk
            if (top >= g + 3 && core.util.Hash.unit(core.util.Hash.mix(h + 3)) < 0.4) {
                int d = (int) (core.util.Hash.unit(core.util.Hash.mix(h + 4)) * 4), bx = x + NX[d], bz = z + NZ[d];
                if ((bx >> 4) == cx && (bz >> 4) == cz && chunk.getBlockState(pos.set(bx, top - 1, bz)).isAir()) chunk.setBlockState(pos, coal, 0);
            }
        }
    }

    /** charredTrees: one spot per CHAR_CELL x CHAR_CELL blocks; trunks CHAR_MIN .. CHAR_MAX tall. */
    static final int CHAR_CELL = 5, CHAR_MIN = 3, CHAR_MAX = 6;
    /** The hottest burnt trees keep this much less of their height (charredTrees). */
    static final double CHAR_HEAT_CUT = 0.75;
    /** At the hottest, this share of the burnt trees is not there at all (charredTrees). */
    static final double CHAR_HEAT_THIN = 0.7;

    /** lavaSnowOff clears snow up to this many blocks over the ground (a drift's or a steep face's snow). */
    static final int LAVA_SNOW_ABOVE = 12;

    /**
     * No falling into powder snow from the surface (WorldSettings.solidPowderSnow;
     * the user, 2026-11-28: "falling into powdered snow is really annoying, so
     * replace the top block for regular snow we cant fall into, leave the other snow
     * below as powdered"): in each column of this chunk, the ground's top block (the
     * first block at or under the terrain's surface that is not air or a plant) is a
     * snow block where it was powder snow. Powder snow under it stays, so digging
     * still finds it. Before the snow drift, which lays its layers on top.
     */
    private static void solidPowderSnow(WorldModel model, ChunkAccess chunk) {
        ColumnPatch p = model.chunk(chunk.getPos().x, chunk.getPos().z);
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState snow = Blocks.SNOW_BLOCK.defaultBlockState();
        for (int i = 0; i < 256; i++) {
            int x = x0 + (i & 15), z = z0 + (i >> 4), g = p.groundY[i];
            for (int y = Math.min(g + 2, chunk.getMaxY()); y >= g - 3; y--) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (s.isAir() || s.canBeReplaced() && !s.is(Blocks.POWDER_SNOW)) continue;   // air, snow layers, grass
                if (s.is(Blocks.POWDER_SNOW)) { chunk.setBlockState(pos, snow); POWDER_TOPS.incrementAndGet(); }
                break;
            }
        }
    }

    /**
     * Bare rock on the steepest slopes (WorldSettings.rockySteepSlopes; the user,
     * 2026-11-30: "if the slope is 2.5:1 (very steep), dont place snow/ice so rock
     * shows up more, this should make mountains have snow peaks but be rocks on
     * their steepest places"). A column whose ground climbs STEEP_ROCK blocks or more
     * per block (the terrain model's ground, the steeper way of the two across it,
     * over 2 blocks each side) loses its snow layers, and the snow blocks, powder
     * snow and ice at its top (down to SNOW_DEPTH blocks) become air, so the rock
     * under them shows; snowy grass under removed snow loses its snow. (They were
     * made stone at first; the user: "dont replace snow/ice with stone ... make them
     * be air".) Water is left (frozen lakes, falls). After the snow
     * drift, so its layers go too; this chunk only.
     * Rejected: slope over 1 block each side (a single step read as a cliff, and
     * flecked ordinary snowfields with stone).
     */
    static final double STEEP_ROCK = 1.7;   // 2.5 at first, then 1.9 ("apply that starting from less steep places now"), then 1.7 (the user, 2026-11-30)
    static final int SNOW_DEPTH = 4;
    /**
     * Ground climbing this many blocks a block or more (fjord walls, sheer cliffs) keeps no
     * snow at all, none laid back (the user, 2026-12-13, seed -5841233233716960082 at 1031 94
     * 137: "in fjords, which are very steep, snow is being placed so sparcely that it looks
     * ugly ... u should probably remove that snow").
     */
    static final double SHEER_ROCK = 3.0;

    private static void bareSteepSlopes(WorldModel model, WorldGenRegion region, ChunkAccess chunk) {
        // How high each column ends up, over this chunk and its 8 neighbours (the user,
        // 2026-11-30, over several rounds):
        //  - Steep columns: their snow and ice come off down to the rock ("make them be
        //    air", not stone), then snow is laid back so that going uphill it rises by
        //    SNOW_RISE_MIN to SNOW_RISE_MAX layers a block ("raise it by 4-5 snow layers
        //    into the slope (so it grows in height, just less than the terrain)"), never
        //    above the ground as it was nor under the rock, which shows where it climbs
        //    faster.
        //  - Gentle ground on top of a face (at or above a steep column within STEEP_TAPER):
        //    at most CAP_SNOW_BLOCKS snow blocks beside the face, one more per block further
        //    ("on top, if there are more than 2 snow blocks, keep only 2").
        //  - Never lower going uphill ("the height level should never decrease while going
        //    uphill"; taking the snow off a steep column left "3 meters of snow, 0 meters of
        //    stone", a hole, seed 4713336808234251245 at 748 -1665): heights in eighths of a
        //    block (snow layers), lowest ground first, repeated until nothing changes; a
        //    column changed here is at least its lower neighbours' surface (a steep one plus
        //    its rise) and level with its neighbours at its own height, so the line across
        //    the slope is level.
        // Rejected (the same day): each steep column down to its highest lower neighbour's
        // ground (snow deeper than a step stayed on top; across the slope 170 169 171 170);
        // the snow level with the gentle ground at the foot (no rock showed: on a slope of 2
        // a block under 3 to 4 blocks of snow, a column's rock is about as high as the snow
        // two columns down); thinning the gentle ground on its own (the surface dropped
        // going uphill, 158 155).
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        final int B = 16, W = 16 + 2 * B;
        int[] g = new int[W * W], rock = new int[W * W], layers = new int[W * W], top8 = new int[W * W];
        boolean[] steep = new boolean[W * W], changes = new boolean[W * W], cave = new boolean[W * W], sheer = new boolean[W * W];
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int k = 0; k < W * W; k++) {
            int x = x0 - B + k % W, z = z0 - B + k / W;
            g[k] = groundAt(model, x, z);
            steep[k] = isSteep(model, x, z);
            sheer[k] = steep[k] && slope(model, x, z) >= SHEER_ROCK;
            rock[k] = g[k];
            if (!region.hasChunk(x >> 4, z >> 4)) continue;
            // The rock under the column's snow (down through air, a snow layer, snow blocks,
            // powder snow and ice), and the snow layer on top.
            for (int y = g[k] + 2; y >= g[k] - SNOW_DEPTH - 2; y--) {
                BlockState s = region.getBlockState(pos.set(x, y, z));
                if (s.is(Blocks.SNOW)) { layers[k] = s.getValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS); rock[k] = y - 1; continue; }
                // Air in the ground is a cave, not snow taken off: the walk stops there, or
                // the snow laid back below filled cave mouths with snow blocks, in any biome
                // (the user, 2026-12-07: a desert's cave mouth, -7559925330536037000 at 683 -1841).
                // Air at the ground's own height over something solid is snow a neighbouring
                // chunk already took off, not a cave (read as a cave, that column counted a
                // block higher and its neighbour here got a snow block back on a bare face: the
                // user, 2026-12-12, "snow at a very steep slope", seed 0 at -12288 182 13659).
                if (s.isAir() && y == g[k] && !region.getBlockState(pos.set(x, y - 1, z)).isAir()) { rock[k] = y - 1; continue; }
                if (s.isAir() && y <= g[k]) { rock[k] = y; cave[k] = true; break; }
                // Grass (or mycelium) at the ground where it snows counts as the snow block the
                // drift makes of it: a neighbouring chunk not snowed yet still has its grass, read
                // as rock its snow reached the ground, and along the slope that kept the snow on
                // this chunk's steep columns while the neighbour later bared its own (the user,
                // 2026-12-19, seed 1529277807575480978 at 1705 87 -5260: "the snow builds up
                // then suddenly stop at the chunk border").
                boolean coldGrass = y == g[k] && (s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.MYCELIUM))
                    && !region.getChunk(x >> 4, z >> 4).getNoiseBiome(x >> 2, (y + 1) >> 2, z >> 2).value()   // (its own chunk: getBiome's blend reads past the region)
                        .warmEnoughToRain(pos.set(x, y + 1, z), region.getSeaLevel());
                pos.set(x, y, z);
                if (s.isAir() || isSnowOrIce(s) || coldGrass) { rock[k] = y - 1; continue; }
                rock[k] = y;
                break;
            }
        }
        for (int k = 0; k < W * W; k++) {
            int full = (g[k] + 1) * 8;
            top8[k] = full;
            if (steep[k]) { top8[k] = (rock[k] + 1) * 8; changes[k] = true; continue; }
            // On top of a face: how far, at most STEEP_TAPER, to a steep column not above it.
            int kx = k % W, kz = k / W, dist = Integer.MAX_VALUE;
            for (int dz = -STEEP_TAPER; dz <= STEEP_TAPER; dz++) for (int dx = -STEEP_TAPER; dx <= STEEP_TAPER; dx++) {
                int nx = kx + dx, nz = kz + dz;
                if (nx < 0 || nz < 0 || nx >= W || nz >= W) continue;
                int n = nz * W + nx;
                if (steep[n] && g[n] <= g[k]) dist = Math.min(dist, Math.max(Math.abs(dx), Math.abs(dz)));
            }
            int snow = g[k] - rock[k], keep = CAP_SNOW_BLOCKS + (dist == Integer.MAX_VALUE ? 99 : dist - 1);
            if (snow > keep) { top8[k] = (rock[k] + 1 + keep) * 8; changes[k] = true; }
        }
        Integer[] order = new Integer[W * W];
        for (int k = 0; k < W * W; k++) order[k] = k;
        java.util.Arrays.sort(order, (p, q) -> Integer.compare(g[p], g[q]));
        for (boolean changed = true; changed; ) {
            changed = false;
            for (int k : order) {
                if (!changes[k] || sheer[k]) continue;                        // (bare rock: nothing laid back)
                int kx = k % W, kz = k / W, e = top8[k];
                int rise = !steep[k] ? 0
                    : core.util.Hash.unit(core.util.Hash.of(model.seed ^ 0x52495345L, x0 - B + kx, z0 - B + kz)) < 0.5 ? SNOW_RISE_MIN : SNOW_RISE_MAX;
                for (int[] dd : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                    int nx = kx + dd[0], nz = kz + dd[1];
                    if (nx < 0 || nz < 0 || nx >= W || nz >= W) continue;
                    int n = nz * W + nx;
                    if (g[n] < g[k]) e = Math.max(e, top8[n] + rise);
                    else if (g[n] == g[k]) e = Math.max(e, top8[n]);
                }
                e = Math.min(e, (g[k] + 1) * 8);
                if (e != top8[k]) { top8[k] = e; changed = true; }
            }
        }
        BlockState air = Blocks.AIR.defaultBlockState(), snowBlock = Blocks.SNOW_BLOCK.defaultBlockState();
        var SNOWY = net.minecraft.world.level.block.state.properties.BlockStateProperties.SNOWY;
        var LAYERS = net.minecraft.world.level.block.SnowLayerBlock.LAYERS;
        for (int i = 0; i < 256; i++) {
            int lx = i & 15, lz = i >> 4, k = (lz + B) * W + lx + B, x = x0 + lx, z = z0 + lz;
            if (!changes[k] || cave[k]) continue;                              // (a cave mouth: left as it is)
            // Clear the snow and ice down to the rock (air, not stone), then lay the snow back
            // up to the column's surface: snow blocks, then the layers left over (on gentle
            // ground cut to whole blocks, its own snow layer back on top).
            for (int y = Math.min(g[k] + 3, chunk.getMaxY()); y > rock[k]; y--) {
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (s.is(Blocks.SNOW) || isSnowOrIce(s)) { chunk.setBlockState(pos, air); STEEP_BARED.incrementAndGet(); }
                else if (!s.isAir()) break;                                    // something else stands there: leave it
            }
            if (sheer[k]) {
                BlockState r = chunk.getBlockState(pos.set(x, rock[k], z));
                if (r.hasProperty(SNOWY) && r.getValue(SNOWY)) chunk.setBlockState(pos, r.setValue(SNOWY, false));
                continue;
            }
            int full = top8[k] / 8, left = top8[k] % 8;
            if (!steep[k] && left == 0) left = Math.min(7, layers[k]);
            if (region.getBiome(pos.set(x, rock[k] + 1, z)).value().warmEnoughToRain(pos, region.getSeaLevel())) continue;   // no snow laid where it rains
            for (int y = rock[k] + 1; y < full; y++) chunk.setBlockState(pos.set(x, y, z), snowBlock);
            if (left > 0 && full > rock[k]) { chunk.setBlockState(pos.set(x, full, z), Blocks.SNOW.defaultBlockState().setValue(LAYERS, left)); STEEP_LAYERS.incrementAndGet(); }
            BlockState r = chunk.getBlockState(pos.set(x, rock[k], z));
            if (top8[k] <= (rock[k] + 1) * 8 && left == 0 && r.hasProperty(SNOWY) && r.getValue(SNOWY)) chunk.setBlockState(pos, r.setValue(SNOWY, false));
        }
    }

    /** Snow blocks kept at most at the top of gentle ground beside a steep face (bareSteepSlopes), one more per block further. */
    static final int CAP_SNOW_BLOCKS = 2;

    /** Snow layer blocks laid on steep faces (bareSteepSlopes), for the self-check's log. */
    public static final java.util.concurrent.atomic.AtomicInteger STEEP_LAYERS = new java.util.concurrent.atomic.AtomicInteger();

    /** Snow layers a steep face's snow rises per block uphill (bareSteepSlopes), by position. */
    static final int SNOW_RISE_MIN = 4, SNOW_RISE_MAX = 5;   // 2 and 3 at first; the user, 2026-11-30: "let it grow by 4-5 snow layers instead"

    private static boolean isSnowOrIce(BlockState s) {
        return s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.POWDER_SNOW) || s.is(Blocks.ICE) || s.is(Blocks.PACKED_ICE) || s.is(Blocks.BLUE_ICE);
    }
    /** Blocks over which snow thins out towards steep bare ground (driftSnow): 1 layer beside it, then one more per block. */
    static final int STEEP_TAPER = 5;

    /** Is the dry column at (x, z) steep enough to go bare (STEEP_ROCK; the steeper way across it, over 2 blocks each side)? */
    static boolean isSteep(WorldModel model, int x, int z) {
        ColumnPatch p = model.chunk(x >> 4, z >> 4);
        if (p.hasWater(p.index(x, z))) return false;
        double gx = (groundAt(model, x + 2, z) - groundAt(model, x - 2, z)) / 4.0;
        double gz = (groundAt(model, x, z + 2) - groundAt(model, x, z - 2)) / 4.0;
        return Math.max(Math.abs(gx), Math.abs(gz)) >= STEEP_ROCK;
    }

    private static int groundAt(WorldModel model, int x, int z) {
        ColumnPatch p = model.chunk(x >> 4, z >> 4);
        return p.groundY[p.index(x, z)];
    }

    /** Snow and ice taken off steep slopes (bareSteepSlopes), for the self-check's log. */
    public static final java.util.concurrent.atomic.AtomicInteger STEEP_BARED = new java.util.concurrent.atomic.AtomicInteger();

    /** Powder snow tops made snow blocks (solidPowderSnow), for the self-check's log. */
    public static final java.util.concurrent.atomic.AtomicInteger POWDER_TOPS = new java.util.concurrent.atomic.AtomicInteger();

    /** Snow drift reach in blocks (the averaging window is (2R+1)^2 columns) and largest step counted per neighbour. */
    private static final int DRIFT_R = 2, DRIFT_STEP_CAP = 2;
    /** Snow layers (eighths of a block) on flat open ground; least on ridges and step tops; most (a snow block plus a layer). */
    private static final int SNOW_FLAT = 5, SNOW_MIN = 2, SNOW_MAX = 9;
    /** Layers added per block the surroundings stand above a column, on average (the drift). */
    private static final double SNOW_DRIFT = 10.0;
    /** Size (blocks) of the 0 .. 2 layer bumps on open snow. */
    private static final double SNOW_BUMP_SIZE = 28.0;   // 7 at first; the user: "too fast ... 4x slower"
    /** Layers at the first covered column under a tree's edge; further in, one. */
    private static final int SNOW_TREE_EDGE = 3;
    /** Window border: the drift's reach, or the ramp up from the water (4 columns). */
    private static final int SNOW_BORDER = 4;
    /** Blocks over which snow thins to one layer towards warmer ground (snowTaper): one layer fewer per block. */
    private static final int SNOW_TAPER = 8;

    /**
     * Snow that smooths the ground (the user, 2026-11-26, over several
     * rounds: "place snow layers in steps so the slopes look smoother, add
     * more snow layers in places where they would realistic accumulate";
     * "im trying to hide dirt and make mountains look smoother"; flat land
     * "at 5, only rising to join up with higher slopes").
     *
     * Vanilla's freeze_top_layer, which has just run for this chunk, lays ONE
     * snow layer on every cold uncovered surface, so a slope stays a
     * staircase of full blocks. Here open ground gets SNOW_FLAT layers plus
     * a drift: SNOW_DRIFT layers per block the columns around it (a
     * (2R+1)^2 window) stand above it on average, each neighbour counted at
     * most DRIFT_STEP_CAP blocks (so a tall cliff drifts like a 2-block
     * bank). Below a 1-block step that makes 9, 7, then 5 going out, and 2,
     * 3, then 5 on the step's top: the snow ramps over the step, hollows
     * fill, and ridges stand thinner (wind-scoured), never under SNOW_MIN.
     * 8 layers and more are a snow block (plus layers on it): a layer block
     * holds at most 8, and a full block walks better.
     *
     * By water (rivers, lakes, sea; "not all of their banks need be 1-layer,
     * only the part touching them"): the columns touching water keep
     * vanilla's one layer; then at most 3, 5, 7 layers going out, a slight
     * slope up from the bank.
     *
     * Under trees (vanilla snows on the leaves, not on the ground beneath):
     * ground where it would snow gets SNOW_TREE_EDGE layers at the edge of
     * the cover (next to open snowy ground), then one further in, so the
     * snow drops over a block instead of all at once ("5 then 2 or 3 or 4
     * then 1"). Water under trees, which vanilla also skips, freezes.
     *
     * Order: surfaces and water come from ColumnPatch and only this chunk is
     * changed, so the shapes do not depend on chunk order. Whether a
     * neighbouring column is open or under a tree is read from the blocks,
     * so at chunk edges it can depend on whether the neighbour's trees exist
     * yet (as vanilla's own snow under late trees does); only the tree-edge
     * ramp uses it.
     *
     * Rejected: smoothing with the terrain's continuous height. Terrain
     * blocks are already rounded from it, so the leftover fraction is under
     * a block and mostly noise; the neighbourhood mean also captures the
     * shelter of hollows, which a fraction cannot.
     */
    private static void driftSnow(WorldGenRegion region, WorldModel model, ChunkAccess chunk) {
        int cx = chunk.getPos().x, cz = chunk.getPos().z, x0 = cx << 4, z0 = cz << 4;
        int maxY = chunk.getMaxY(), seaLevel = region.getSeaLevel();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        final int b = SNOW_BORDER, side = 16 + 2 * b;
        int[] surf = new int[side * side];                   // surface of this chunk plus a border of b, from ColumnPatch
        boolean[] wet = new boolean[side * side];
        boolean[] open = new boolean[side * side];           // snow lies on the column's own surface (not under a tree)
        boolean[] path = new boolean[side * side];           // a village street's dirt path is the column's ground (villageInteriors)
        for (int dz = 0; dz < side; dz++) {
            for (int dx = 0; dx < side; dx++) {
                int x = x0 - b + dx, z = z0 - b + dz, k = dz * side + dx;
                ColumnPatch q = model.chunk(x >> 4, z >> 4);
                int j = ((z & 15) << 4) | (x & 15);
                wet[k] = q.hasWater(j);
                surf[k] = wet[k] ? Math.max(q.waterY[j], q.groundY[j]) : q.groundY[j];
                if (!wet[k] && surf[k] + 1 < maxY && region.hasChunk(x >> 4, z >> 4)) {
                    BlockState s = region.getBlockState(pos.set(x, surf[k] + 1, z));
                    open[k] = s.is(Blocks.SNOW) || s.is(Blocks.SNOW_BLOCK);
                    path[k] = model.settings.villageInteriors && region.getBlockState(pos.set(x, surf[k], z)).is(Blocks.DIRT_PATH);
                }
            }
        }
        // Towards warmer ground (WorldSettings.snowTaper; the user, 2026-11-28: "once
        // a biome with snow layers ends, make the layers slowly drop in level as
        // they fall towards the new warmer biome"): a column SNOW_TAPER or fewer
        // blocks (square distance) from ground warm enough to rain on gets at most
        // that many layers: 1 at the last snowy column, then 2, 3 ... going in, so
        // a deep drift no longer ends in a wall of snow at the biome's edge.
        // Warm: the biome at the column's surface (as vanilla's snow test), read
        // for this chunk and SNOW_TAPER blocks round it; a neighbouring chunk
        // not in the region counts as cold (no cap from it).
        // Rejected: thinning by temperature alone (a gentle gradient left whole
        // biomes at 1-3 layers), and a fixed short ramp (the water's 1, 3, 5, 7:
        // "slowly").
        final int tb = SNOW_TAPER, tside = 16 + 2 * tb;
        boolean[] warm = null;
        if (model.settings.snowTaper) {
            warm = new boolean[tside * tside];
            for (int dz = 0; dz < tside; dz++) for (int dx = 0; dx < tside; dx++) {
                int x = x0 - tb + dx, z = z0 - tb + dz;
                if (!region.hasChunk(x >> 4, z >> 4)) continue;
                ColumnPatch q = model.chunk(x >> 4, z >> 4);
                int j = ((z & 15) << 4) | (x & 15);
                int y = (q.hasWater(j) ? Math.max(q.waterY[j], q.groundY[j]) : q.groundY[j]) + 1;
                if (y >= maxY) continue;
                pos.set(x, y, z);
                warm[dz * tside + dx] = region.getBiome(pos).value().warmEnoughToRain(pos, seaLevel);
            }
        }
        // Steep columns round this chunk (bareSteepSlopes' test), for the taper towards them.
        final int sside = 16 + 2 * STEEP_TAPER;
        boolean[] steep = null;
        if (model.settings.rockySteepSlopes) {
            steep = new boolean[sside * sside];
            for (int dz = 0; dz < sside; dz++) for (int dx = 0; dx < sside; dx++)
                steep[dz * sside + dx] = isSteep(model, x0 - STEEP_TAPER + dx, z0 - STEEP_TAPER + dz);
        }
        BlockState layer = Blocks.SNOW.defaultBlockState();
        var LAYERS = net.minecraft.world.level.block.SnowLayerBlock.LAYERS;
        int n = (2 * DRIFT_R + 1) * (2 * DRIFT_R + 1) - 1;
        for (int i = 0; i < 256; i++) {
            int lx = i & 15, lz = i >> 4, c = (lz + b) * side + lx + b, top = surf[c];
            int x = x0 + lx, z = z0 + lz;
            if (top + 2 >= maxY) continue;
            if (wet[c]) {
                freezeUnderTree(region, chunk, pos, x, top, z, seaLevel);
                continue;
            }
            int waterDist = SNOW_BORDER + 1;                 // square distance to the nearest water, up to the border
            for (int dz = -SNOW_BORDER; dz <= SNOW_BORDER; dz++)
                for (int dx = -SNOW_BORDER; dx <= SNOW_BORDER; dx++)
                    if (wet[c + dz * side + dx]) waterDist = Math.min(waterDist, Math.max(Math.abs(dx), Math.abs(dz)));
            int waterCap = waterDist > SNOW_BORDER ? SNOW_MAX : 2 * waterDist - 1;   // 1 touching, then 3, 5, 7
            if (warm != null) {                              // and 1, 2, 3 ... from warmer ground (snowTaper)
                int tc = (lz + tb) * tside + lx + tb, warmDist = tb + 1;
                for (int dz = -tb; dz <= tb; dz++)
                    for (int dx = -tb; dx <= tb; dx++)
                        if (warm[tc + dz * tside + dx]) warmDist = Math.min(warmDist, Math.max(Math.abs(dx), Math.abs(dz)));
                if (warmDist <= tb) waterCap = Math.min(waterCap, warmDist);
            }
            // Towards bare steep ground (bareSteepSlopes; the user, 2026-11-30: "make the
            // transition into these steep parts of the mountain smoother: snow layer size
            // decreases to 1 or 2 or 3 before it reaches it, this gradual decline can reach
            // 5 blocks"): within STEEP_TAPER blocks (square distance) of a steep column, at
            // most that many layers: 1 beside it, then 2, 3, 4, 5.
            if (steep != null) {
                int sc = (lz + STEEP_TAPER) * sside + lx + STEEP_TAPER, steepDist = STEEP_TAPER + 1;
                for (int dz = -STEEP_TAPER; dz <= STEEP_TAPER; dz++)
                    for (int dx = -STEEP_TAPER; dx <= STEEP_TAPER; dx++)
                        if (steep[sc + dz * sside + dx]) steepDist = Math.min(steepDist, Math.max(Math.abs(dx), Math.abs(dz)));
                if (steepDist >= 1 && steepDist <= STEEP_TAPER) waterCap = Math.min(waterCap, steepDist);
            }
            // Village paths (WorldSettings.villageInteriors; the user, 2026-11-28:
            // "remove snow from village paths, leaving at most 1 layer of snow"):
            // snow cannot lie on dirt path itself (its top is not a full block),
            // but the grass, podzol and coarse dirt mixed into a street got the
            // drift's 5 to 9 layers, mounds along the way. A column with dirt path
            // on it or beside it (8 neighbours) keeps vanilla's one layer.
            for (int dz = -1; dz <= 1; dz++)
                for (int dx = -1; dx <= 1; dx++)
                    if (path[c + dz * side + dx]) waterCap = 1;
            BlockState s = chunk.getBlockState(pos.set(x, top + 1, z));
            int layers;
            if (s.isAir()) {
                // Under a tree: SNOW_TREE_EDGE next to open snowy ground, else one.
                if (region.getBiome(pos).value().warmEnoughToRain(pos, seaLevel) || !layer.canSurvive(region, pos)) continue;
                boolean edge = false;
                for (int k = 0; k < 4; k++) if (open[c + NZ[k] * side + NX[k]]) edge = true;
                layers = Math.min(waterCap, edge ? SNOW_TREE_EDGE : 1);
                markSnowy(chunk, pos.set(x, top, z));
            } else if (s.is(Blocks.SNOW)) {
                int sum = 0;
                for (int dz = -DRIFT_R; dz <= DRIFT_R; dz++) {
                    for (int dx = -DRIFT_R; dx <= DRIFT_R; dx++) {
                        if (dx == 0 && dz == 0) continue;
                        int d = surf[c + dz * side + dx] - top;
                        sum += Math.max(-DRIFT_STEP_CAP, Math.min(DRIFT_STEP_CAP, d));
                    }
                }
                double fill = (double) sum / n;              // blocks the surroundings stand above this column, on average
                // Small bumps on flat snow (the user, 2026-11-26: "flat snow regions
                // look too flat ... adds 0 to 2 layers"): simplex noise about
                // SNOW_BUMP_SIZE blocks across, rounded to 0, 1 or 2 extra layers.
                double bump = 1.0 + 1.6 * core.util.Noise.simplex(model.seed + 81, x / SNOW_BUMP_SIZE, z / SNOW_BUMP_SIZE);
                int extra = Math.max(0, Math.min(2, (int) Math.round(bump)));
                layers = Math.max(SNOW_MIN, Math.min(SNOW_MAX, SNOW_FLAT + extra + (int) Math.round(fill * SNOW_DRIFT)));
                layers = Math.min(layers, waterCap);
                if (layers <= s.getValue(LAYERS)) continue;
            } else {
                continue;                                    // something else stands on the ground
            }
            // Grass (and mycelium) under more than one layer turns to dirt on
            // random ticks (SpreadingSnowyDirtBlock: only a single layer lets
            // light through, any deeper snow "smothers" it), and the step sides
            // of a snowy slope then showed brown dirt where the snowy grass side
            // was (the user, 2026-11-26: "snow layers are disappearing with
            // time"). Under deeper snow the ground block becomes a snow block,
            // which stays white on its sides and never changes.
            // Rejected: snowy podzol (also stable, also snowy-sided), since
            // digging the snow away showed podzol in snowy plains.
            if (layers >= 2) {
                BlockState g = chunk.getBlockState(pos.set(x, top, z));
                if (g.is(Blocks.GRASS_BLOCK) || g.is(Blocks.MYCELIUM)) chunk.setBlockState(pos, Blocks.SNOW_BLOCK.defaultBlockState());
            }
            if (layers < 8) {
                chunk.setBlockState(pos.set(x, top + 1, z), layer.setValue(LAYERS, layers));
            } else {
                if (layers > 8 && !chunk.getBlockState(pos.set(x, top + 2, z)).isAir()) layers = 8;   // something above: just the block
                chunk.setBlockState(pos.set(x, top + 1, z), Blocks.SNOW_BLOCK.defaultBlockState());
                if (layers > 8) chunk.setBlockState(pos.set(x, top + 2, z), layer.setValue(LAYERS, layers - 8));
            }
        }
    }

    /**
     * Still water under a tree in a cold place becomes ice, as vanilla's
     * freeze_top_layer does for uncovered water (it skips water under
     * leaves). Same test as vanilla and freezeFlowingTops: not warm enough
     * to rain at the water, biome taken just above it.
     */
    private static void freezeUnderTree(WorldGenRegion region, ChunkAccess chunk, BlockPos.MutableBlockPos pos, int x, int top, int z, int seaLevel) {
        BlockState w = chunk.getBlockState(pos.set(x, top, z));
        if (!w.is(Blocks.WATER) || !w.getFluidState().isSource()) return;
        if (!chunk.getBlockState(pos.set(x, top + 1, z)).isAir()) return;
        if (region.getBiome(pos).value().warmEnoughToRain(pos.set(x, top, z), seaLevel)) return;
        chunk.setBlockState(pos, ICE);
    }

    /** Grass, podzol and mycelium under snow show their snowy side, as vanilla's freeze_top_layer sets it. */
    private static void markSnowy(ChunkAccess chunk, BlockPos pos) {
        BlockState g = chunk.getBlockState(pos);
        var SNOWY = net.minecraft.world.level.block.state.properties.BlockStateProperties.SNOWY;
        if (g.hasProperty(SNOWY) && !g.getValue(SNOWY)) chunk.setBlockState(pos, g.setValue(SNOWY, true));
    }

    private static final BlockState ICE = Blocks.ICE.defaultBlockState();

    /**
     * Vanilla freezes only STILL water (the freeze_top_layer feature, which has
     * just run for this chunk, and random ticks later), never flowing water.
     * Below a 1-block step the higher creek continues as flowing water over
     * the pool beneath it (a ramp, ColumnPatch.flow), so in cold places every
     * step left a strip of open water across the frozen river. Here a flowing
     * top becomes ice wherever vanilla would freeze still water at the same
     * spot: same test (not warm enough to rain at the water block, biome taken
     * at the block above, uncovered). At a waterfall foot the falling water
     * under the top freezes too, since falling water under ice would have
     * nothing feeding it.
     *
     * Order independence: only this chunk is changed, from its own biomes and
     * columns; placeWater (also run for neighbours' decorations) only rewrites
     * air and water, so the ice stays.
     */
    private static void freezeFlowingTops(WorldGenRegion region, WorldModel model, ChunkAccess chunk) {
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        ColumnPatch p = model.chunk(chunk.getPos().x, chunk.getPos().z);
        int seaLevel = region.getSeaLevel(), maxY = chunk.getMaxY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            if (!p.hasWater(i) || p.flow[i] == 0) continue;           // flow > 0: a flowing top above the still pool
            int x = x0 + (i & 15), z = z0 + (i >> 4), top = p.waterY[i];
            if (top >= maxY) continue;
            BlockState s = chunk.getBlockState(pos.set(x, top, z));
            if (!s.is(Blocks.WATER) || s.getFluidState().isSource()) continue;   // replaced by a structure, or not ours
            if (!chunk.getBlockState(pos.set(x, top + 1, z)).isAir()) continue;  // covered: vanilla leaves such water open
            var biome = region.getBiome(pos.set(x, top + 1, z));
            if (biome.value().warmEnoughToRain(pos.set(x, top, z), seaLevel)) continue;
            for (int y = top; y > p.poolY[i]; y--) {
                BlockState w = chunk.getBlockState(pos.set(x, y, z));
                if (w.is(Blocks.WATER) && !w.getFluidState().isSource()) chunk.setBlockState(pos, ICE);
            }
        }
    }

    private static boolean hasStructures(ChunkAccess chunk) {
        for (var refs : chunk.getAllReferences().values()) if (!refs.isEmpty()) return true;
        return false;
    }

    @Override
    public int getBaseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor level, RandomState randomState) {
        int h = super.getBaseHeight(x, z, type, level, randomState);
        if (type == Heightmap.Types.WORLD_SURFACE_WG || type == Heightmap.Types.WORLD_SURFACE) {
            WorldModel model = modelOf(randomState);
            if (model != null) {
                ColumnPatch p = ResonicDensity.patch(model, x, z);
                int i = ResonicDensity.index(x, z);
                if (p.hasWater(i)) h = Math.max(h, p.waterY[i] + 1);
            }
        }
        return h;
    }

    /**
     * Water pass: between the bed and the water surface of every wet column,
     * air and plain water blocks get the intended water state (still, falling
     * or flowing; see RiverWater). Other blocks (structure pieces, waterlogged
     * plants) are left alone.
     */
    private static void placeWater(WorldModel model, ChunkAccess chunk) {
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        ColumnPatch p = model.chunk(chunk.getPos().x, chunk.getPos().z);
        int minY = chunk.getMinY(), maxY = chunk.getMaxY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 256; i++) {
            if (!p.hasWater(i)) continue;
            int top = Math.min(p.waterY[i], maxY);
            for (int y = Math.max(p.groundY[i] + 1, minY); y <= top; y++) {
                pos.set(x0 + (i & 15), y, z0 + (i >> 4));
                BlockState s = chunk.getBlockState(pos);
                if (s.isAir() || s.is(Blocks.WATER)) {
                    BlockState want = RiverWater.at(p, i, y);
                    if (s != want) chunk.setBlockState(pos, want);
                }
            }
        }
    }

    /**
     * Repair pass: beds and banks that were opened become solid again: by
     * carvers (caves, ravines), and by vanilla's swamp puddles (its surface
     * rule turns swamp ground at y 62, mangrove swamp ground at y 60, into
     * water, which on a bank or a bed lets the river through).
     *
     * The top SOIL_REPAIR blocks are filled with the column's own soil (the
     * first soil block below the hole; dirt if there is none, sand in sandy
     * biomes), the top block of a dry bank with grass where that soil is
     * dirt; deeper holes with stone. Until 2026-11-19 every hole got stone,
     * and since swamp rivers lie at about y 62 their banks and beds were full
     * of it (the user: "river banks in swamps are made of stone"; self-check
     * near 1320 -1760 on seed 2026: 64 bank and 33 bed tops of stone there).
     */
    private void repairSeals(WorldModel model, ChunkAccess chunk) {
        int x0 = chunk.getPos().getMinBlockX(), z0 = chunk.getPos().getMinBlockZ();
        ColumnPatch p = model.chunk(chunk.getPos().x, chunk.getPos().z);
        BlockState stone = generatorSettings().value().defaultBlock();
        int minY = chunk.getMinY(), maxY = chunk.getMaxY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        // Blocks a waterfall blasted out (fallBlasts) stay open: refilled here,
        // the banks and beds round its pool came back (the user, 2026-12-10:
        // the blast was "not removing river banks at all").
        java.util.Set<Long> blasted = new java.util.HashSet<>();
        core.terrain.FallBlast.carve(model, chunk.getPos().x, chunk.getPos().z, (bx, by, bz, w) -> blasted.add(BlockPos.asLong(bx, by, bz)));
        for (int i = 0; i < 256; i++) {
            if ((p.flags[i] & ColumnPatch.SEALED) == 0) continue;
            int x = x0 + (i & 15), z = z0 + (i >> 4), top = Math.min(p.groundY[i], maxY), bottom = Math.max(p.sealBottomY[i], minY);
            for (int y = top; y >= bottom; y--) {             // top down: a hole's soil is looked up below it
                if (!blasted.isEmpty() && blasted.contains(BlockPos.asLong(x, y, z))) continue;
                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                if (!s.isAir() && s.getFluidState().isEmpty()) continue;
                BlockState fill = stone;
                if (y > top - SOIL_REPAIR) {
                    BlockState soil = soilBelow(chunk, pos, x, y, z, Math.max(bottom, top - SOIL_REPAIR - 4), stone);
                    fill = soil;
                    if (y == top && !p.hasWater(i) && soil.is(Blocks.DIRT)) fill = Blocks.GRASS_BLOCK.defaultBlockState();
                }
                chunk.setBlockState(pos.set(x, y, z), fill);
            }
        }
    }

    /** How many blocks under a sealed column's top are repaired with soil rather than stone. */
    private static final int SOIL_REPAIR = 4;

    /**
     * The soil to fill a hole at (x, y, z) with: the first solid block below it
     * down to y lowest (grass, podzol and mycelium give dirt); if that is
     * stone or nothing is found, dirt, or sand where the biome is sandy.
     */
    private static BlockState soilBelow(ChunkAccess chunk, BlockPos.MutableBlockPos pos, int x, int y, int z, int lowest, BlockState stone) {
        for (int yy = y - 1; yy >= lowest; yy--) {
            BlockState s = chunk.getBlockState(pos.set(x, yy, z));
            if (s.isAir() || !s.getFluidState().isEmpty()) continue;
            if (s.is(stone.getBlock()) || s.is(Blocks.DEEPSLATE) || !s.isSolidRender()) break;
            if (s.is(Blocks.GRASS_BLOCK) || s.is(Blocks.PODZOL) || s.is(Blocks.MYCELIUM)) return Blocks.DIRT.defaultBlockState();
            return s;
        }
        String b = chunk.getNoiseBiome(x >> 2, y >> 2, z >> 2).unwrapKey().map(k -> k.identifier().getPath()).orElse("");
        if (b.contains("desert") || b.contains("beach")) return Blocks.SAND.defaultBlockState();
        if (b.contains("badlands")) return Blocks.RED_SAND.defaultBlockState();
        return Blocks.DIRT.defaultBlockState();
    }
}
