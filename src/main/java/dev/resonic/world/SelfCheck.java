package dev.resonic.world;

import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import dev.resonic.Resonic;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;

/**
 * Compares real generated chunks with what core/ intended (ColumnPatch).
 * Used by "/resonic verify" and by the automatic run with -Dresonic.selfcheck.
 *
 * Checked per column:
 *   water   - a wet column has water (or ice) at its water surface y
 *   overtop - nothing liquid directly above that surface
 *   seal    - every block of the sealed range (beds, banks) is solid
 * Reported, not counted as errors:
 *   ground  - top solid block differs from groundY in unsealed columns
 *             (caves opening at the surface, structures and features do that)
 */
public final class SelfCheck {
    private SelfCheck() {}

    public record Result(int chunks, int columns, int wetColumns, int waterMissing, int waterOvertop, int sealBroken,
                         int biomeWrong, int groundDiffers, List<String> samples) {
        public boolean ok() {
            return waterMissing == 0 && waterOvertop == 0 && sealBroken == 0 && biomeWrong == 0;
        }

        public String summary() {
            return chunks + " chunks, " + columns + " columns (" + wetColumns + " wet): water missing " + waterMissing
                + ", water above surface " + waterOvertop + ", broken seals " + sealBroken + ", wrong biomes " + biomeWrong
                + "; unsealed ground differing (informational) " + groundDiffers;
        }
    }

    /**
     * Picks up to maxChunks chunks within radiusChunks of (centerCx, centerCz),
     * preferring ones that contain river or lake water, generates them fully
     * and checks them. Must run on the server thread.
     */
    public static Result run(ServerLevel level, WorldModel model, int centerCx, int centerCz, int radiusChunks, int maxChunks) {
        return run(level, model, centerCx, centerCz, radiusChunks, maxChunks, false);
    }

    /** tickLava: also give every lava block a fluid tick and count what changes (alters the world: self-check worlds only). */
    public static Result run(ServerLevel level, WorldModel model, int centerCx, int centerCz, int radiusChunks, int maxChunks, boolean tickLava) {
        int lavaUnsettled = 0;
        String unsettledNote = null;
        List<int[]> wet = new ArrayList<>(), dry = new ArrayList<>();
        for (int dz = -radiusChunks; dz <= radiusChunks; dz++) {
            for (int dx = -radiusChunks; dx <= radiusChunks; dx++) {
                ColumnPatch p = model.chunk(centerCx + dx, centerCz + dz);
                boolean inland = false;
                for (int i = 0; i < 256 && !inland; i++) inland = (p.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0 || p.hasLava(i);
                (inland ? wet : dry).add(new int[] {centerCx + dx, centerCz + dz});
            }
        }
        // Informational: waterfalls near the centre (where FallBlast cuts), nearest first.
        int ccx = (centerCx << 4) + 8, ccz = (centerCz << 4) + 8;
        List<double[]> falls = new ArrayList<>(model.fallsNear(ccx - 1024, ccz - 1024, ccx + 1024, ccz + 1024));
        falls.sort(java.util.Comparator.comparingDouble(f -> Math.hypot(f[0] - ccx, f[1] - ccz)));
        StringBuilder fallNote = new StringBuilder();
        for (int k = 0; k < Math.min(6, falls.size()); k++) {
            double[] f = falls.get(k);
            fallNote.append(k == 0 ? "" : ", ").append((int) Math.floor(f[0])).append(' ').append((int) f[4]).append(' ').append((int) Math.floor(f[1]))
                .append(" (drop ").append((int) f[5]).append(')');
        }
        List<int[]> chosen = new ArrayList<>();
        // Spread the picks over the candidates instead of taking a corner.
        int wantWet = Math.min(wet.size(), maxChunks * 3 / 4);
        for (int k = 0; k < wantWet; k++) chosen.add(wet.get((int) ((long) k * wet.size() / wantWet)));
        int wantDry = Math.min(dry.size(), maxChunks - chosen.size());
        for (int k = 0; k < wantDry; k++) chosen.add(dry.get((int) ((long) k * dry.size() / wantDry)));

        int columns = 0, wetColumns = 0, missing = 0, overtop = 0, seal = 0, ground = 0, covered = 0;
        int biomeWrong = 0, cane = 0, levelBanks = 0, flowCols = 0, flowDiffers = 0, fishSpots = 0, fishRule = 0, fishBiome = 0;
        int shielded = 0, breached = 0, riverSurfaces = 0, riverBiomeSurfaces = 0, coldRiverBiome = 0, banks = 0, riverBanks = 0;
        int coastGuarded = 0, coastBreached = 0, sandCliffs = 0;
        int blastBlocks = 0, blastRefilled = 0, grottoColumns = 0, grottoFilled = 0, stonySea = 0, stonySeaSand = 0, stillLeaks = 0;
        int stackColumns = 0, stackBreached = 0, stackSand = 0;
        int frozenTops = 0, openColdTops = 0, wallColumns = 0, wallBlocks = 0, wallStone = 0;
        int lavaSteps = 0, lavaColumns = 0, lavaMissing = 0, lavaOpen = 0, lavaFlammable = 0, pipeBlocks = 0, pipeMissing = 0, pipeOpen = 0, seaMagma = 0, seaMagmaBubbles = 0, riftLava = 0, riftLavaMissing = 0, riftLavaOpen = 0, tunnelBlocks = 0, tunnelMissing = 0, tunnelOpen = 0, noSnowColumns = 0, noSnowSnowy = 0;
        String lavaNote = null, burnNote = null;
        List<String> flowSamples = new ArrayList<>();
        java.util.Set<String> biomesSeen = new java.util.TreeSet<>();
        String coveredNote = null, swampTreeNote = null, strayDiskNote = null, boulderNote = null, stoneTopNote = null;
        int swampTrees = 0, boulders = 0, strayDisk = 0, nearDisk = 0, bedDisk = 0;
        java.util.Map<String, Integer> stoneTops = new java.util.TreeMap<>();
        List<String> samples = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int[] c : chosen) {
            ChunkAccess chunk = level.getChunk(c[0], c[1]);     // generates to FULL if needed
            ColumnPatch p = model.chunk(c[0], c[1]);
            int x0 = c[0] << 4, z0 = c[1] << 4;
            // Blocks a waterfall blasted out (core FallBlast): open on purpose.
            java.util.Set<Long> blasted = new java.util.HashSet<>();
            core.terrain.FallBlast.carve(model, c[0], c[1], (bx, by, bz, w) -> blasted.add(BlockPos.asLong(bx, by, bz)));
            blastBlocks += blasted.size();
            if (!blasted.isEmpty() && structuresIn(level, chunk).isEmpty())
                for (long q : blasted) if (chunk.getBlockState(BlockPos.of(q)).isSolidRender()) {
                    blastRefilled++;
                    if (samples.size() < 8) samples.add("blasted block solid again at " + BlockPos.of(q).toShortString() + " (" + chunk.getBlockState(BlockPos.of(q)).getBlock() + ")");
                }
            // Biomes stored in the chunk must be the ones core/ intends (4 samples per chunk, at the surface).
            for (int k = 0; k < 4; k++) {
                int x = x0 + 2 + (k & 1) * 8, z = z0 + 2 + (k >> 1) * 8;
                int y = p.groundY[((z & 15) << 4) | (x & 15)];
                String got = name(chunk.getNoiseBiome(x >> 2, y >> 2, z >> 2));
                // What the biome source answers for this cell when asked directly
                // with the world's own climate sampler. (Catches the chunk being
                // filled through a different sampler; see ResonicChunkGenerator.createBiomes.)
                String want = name(level.getChunkSource().getGenerator().getBiomeSource()
                    .getNoiseBiome(x >> 2, y >> 2, z >> 2, level.getChunkSource().randomState().sampler()));
                biomesSeen.add(got);
                if (!want.equals(got)) {
                    biomeWrong++;
                    if (samples.size() < 8) samples.add("biome at " + x + " " + y + " " + z + " is " + got + ", expected " + want);
                }
            }
            for (int i = 0; i < 256; i++) {
                int x = x0 + (i & 15), z = z0 + (i >> 4);
                columns++;
                // Lava (core.terrain.LavaFlows): there to its level, never beside air
                // or a fluid other than lava (within the chunk), nothing that burns near.
                if (p.hasLava(i)) {
                    lavaColumns++;
                    if (p.lavaY[i] > p.lavaPoolY[i]) lavaSteps++;
                    for (int y = p.groundY[i] + 1; y <= p.lavaY[i]; y++) {
                        BlockState want = RiverWater.lavaAt(p, i, y), got = chunk.getBlockState(pos.set(x, y, z));
                        if (got != want) {
                            lavaMissing++;
                            if (lavaNote == null) lavaNote = "e.g. at " + x + " " + y + " " + z + " found " + got + ", meant " + want;
                            break;
                        }
                    }
                    // Sources must have lava or rock beside them at every height (flowing and falling
                    // lava on lava does not spread sideways, so beside those air is fine).
                    for (int y = p.groundY[i] + 1; y <= p.lavaPoolY[i]; y++) for (int k = 0; k < 4; k++) {
                        int nx = (i & 15) + (k == 0 ? 1 : k == 1 ? -1 : 0), nz = (i >> 4) + (k == 2 ? 1 : k == 3 ? -1 : 0);
                        if (nx < 0 || nz < 0 || nx > 15 || nz > 15) continue;
                        BlockState s = chunk.getBlockState(pos.set(x0 + nx, y, z0 + nz));
                        if (!s.is(Blocks.LAVA) && !s.isSolidRender()) {
                            lavaOpen++;
                            if (lavaNote == null) lavaNote = "e.g. beside " + x + " " + y + " " + z + ": " + s.getBlock();
                        }
                    }
                    for (int dz = -3; dz <= 3; dz++) for (int dx = -3; dx <= 3; dx++) for (int dy = 0; dy <= 4; dy++) {
                        int nx = (i & 15) + dx, nz = (i >> 4) + dz;
                        if (nx < 0 || nz < 0 || nx > 15 || nz > 15) continue;
                        if (chunk.getBlockState(pos.set(x0 + nx, p.lavaY[i] + dy, z0 + nz)).ignitedByLava()) { lavaFlammable++; if (burnNote == null) burnNote = chunk.getBlockState(pos).getBlock() + " at " + (x0 + nx) + " " + (p.lavaY[i] + dy) + " " + (z0 + nz) + " by lava at " + x + " " + p.lavaY[i] + " " + z + " rock " + p.rock[i]; }
                    }
                }
                // Lava conduits (ColumnPatch.PIPE_LAVA): lava from above the bedrock to the
                // lava level, every neighbour within the chunk lava or solid at every height.
                if (p.pipe[i] == ColumnPatch.PIPE_LAVA && p.hasLava(i)) {
                    for (int y = chunk.getMinY() + 1; y <= p.lavaY[i]; y++) {
                        BlockState b = chunk.getBlockState(pos.set(x, y, z));
                        if (b.is(Blocks.BEDROCK)) continue;
                        pipeBlocks++;
                        if (!b.is(Blocks.LAVA)) { pipeMissing++; if (lavaNote == null) lavaNote = "conduit at " + x + " " + y + " " + z + ": " + b.getBlock(); }
                        for (int k = 0; k < 4; k++) {
                            int nx = (i & 15) + (k == 0 ? 1 : k == 1 ? -1 : 0), nz = (i >> 4) + (k == 2 ? 1 : k == 3 ? -1 : 0);
                            if (nx < 0 || nz < 0 || nx > 15 || nz > 15) continue;
                            BlockState s = chunk.getBlockState(pos.set(x0 + nx, y, z0 + nz));
                            if (!s.is(Blocks.LAVA) && !s.isSolidRender()) { pipeOpen++; if (lavaNote == null) lavaNote = "beside conduit " + (x0 + nx) + " " + y + " " + (z0 + nz) + ": " + s.getBlock(); }
                        }
                    }
                }
                // Lava tunnels from flank vents (ColumnPatch.tunLo): lava, and every block round
                // it within the chunk (sides, under, over) lava or solid.
                short[] spans = p.tunnelSpans(i);                 // tunnels and magma chambers, up to three spans
                if (spans != null) for (int j = 0; j < spans.length; j += 2) {
                    if (spans[j] == ColumnPatch.NO_WATER) continue;
                    for (int y = Math.max(chunk.getMinY() + 1, spans[j]); y <= spans[j + 1]; y++) {
                        tunnelBlocks++;
                        if (!chunk.getBlockState(pos.set(x, y, z)).is(Blocks.LAVA)) { tunnelMissing++; if (lavaNote == null) lavaNote = "tunnel at " + x + " " + y + " " + z + ": " + chunk.getBlockState(pos).getBlock(); continue; }
                        for (int k = 0; k < 6; k++) {
                            int nx = (i & 15) + (k == 0 ? 1 : k == 1 ? -1 : 0), nz = (i >> 4) + (k == 2 ? 1 : k == 3 ? -1 : 0), ny = y + (k == 4 ? 1 : k == 5 ? -1 : 0);
                            if (nx < 0 || nz < 0 || nx > 15 || nz > 15) continue;
                            BlockState s = chunk.getBlockState(pos.set(x0 + nx, ny, z0 + nz));
                            if (!s.is(Blocks.LAVA) && !s.isSolidRender()) { tunnelOpen++; if (lavaNote == null) lavaNote = "beside tunnel " + (x0 + nx) + " " + ny + " " + (z0 + nz) + ": " + s.getBlock(); }
                        }
                    }
                }
                // No snow on lava streams, their cooled tails and burnt margins (ColumnPatch.noSnow): none in the top block or over it.
                if (p.noSnow[i]) {
                    noSnowColumns++;
                    for (int y = p.groundY[i]; y <= Math.min(chunk.getMaxY(), p.groundY[i] + 12); y++) {
                        BlockState s = chunk.getBlockState(pos.set(x, y, z));
                        if (s.is(Blocks.SNOW) || s.is(Blocks.SNOW_BLOCK) || s.is(Blocks.POWDER_SNOW) || s.is(Blocks.ICE) || s.is(Blocks.PACKED_ICE)) { noSnowSnowy++; if (lavaNote == null) lavaNote = "snow on a lava stream at " + x + " " + y + " " + z; break; }
                    }
                }
                if (p.hasWater(i) && (p.flags[i] & ColumnPatch.OCEAN) != 0 && chunk.getBlockState(pos.set(x, p.groundY[i], z)).is(Blocks.MAGMA_BLOCK)) {
                    seaMagma++;
                    if (chunk.getBlockState(pos.set(x, p.groundY[i] + 1, z)).is(Blocks.BUBBLE_COLUMN)) seaMagmaBubbles++;
                }
                // Lava under the rifts' magma (ResonicChunkGenerator.riftLava): there, and
                // every block round it (sides within the chunk, above, below) solid or lava.
                int[] rl = ResonicChunkGenerator.riftLavaRange(model, x, z);
                if (rl != null) {
                    for (int y = rl[0]; y <= rl[1]; y++) {
                        riftLava++;
                        if (!chunk.getBlockState(pos.set(x, y, z)).is(Blocks.LAVA)) { riftLavaMissing++; continue; }
                        for (int k = 0; k < 6; k++) {
                            int nx = (i & 15) + (k == 0 ? 1 : k == 1 ? -1 : 0), nz = (i >> 4) + (k == 2 ? 1 : k == 3 ? -1 : 0), ny = y + (k == 4 ? 1 : k == 5 ? -1 : 0);
                            if (nx < 0 || nz < 0 || nx > 15 || nz > 15) continue;
                            BlockState s = chunk.getBlockState(pos.set(x0 + nx, ny, z0 + nz));
                            if (!s.is(Blocks.LAVA) && !s.isSolidRender()) { riftLavaOpen++; if (lavaNote == null) lavaNote = "rift lava open at " + (x0 + nx) + " " + ny + " " + (z0 + nz) + ": " + s.getBlock(); }
                        }
                    }
                }
                if (p.hasWater(i)) {
                    wetColumns++;
                    if ((p.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0 && isDiskBlock(chunk.getBlockState(pos.set(x, p.groundY[i], z)))) {
                        String b = name(chunk.getNoiseBiome(x >> 2, p.groundY[i] >> 2, z >> 2));
                        if (!(b.contains("desert") || b.contains("beach") || b.contains("badlands") || b.contains("gravelly")
                            || b.contains("shore") || b.contains("ocean") || b.contains("river"))) bedDisk++;
                    }
                    BlockState top = chunk.getBlockState(pos.set(x, p.waterY[i], z));
                    if (!isWaterish(top)) {
                        // Structures adapt terrain (vanilla "beard") and place blocks;
                        // where one sits on a river, its blocks win. Report those apart.
                        // So are swamp trees: vanilla grows them on the bottom under up
                        // to 2 blocks of water (trees_swamp: surface_water_depth_filter),
                        // and the land biome reaches 3 blocks onto rivers and lakes
                        // (RiverRasterizer.BIOME_INSET), all across a narrow channel.
                        // And the mossy boulders of old growth taiga (forest_rock): the
                        // feature sinks through water to the first dirt or stone, so in
                        // shallow water a boulder fills the top water block (vanilla
                        // does the same in its own rivers there). And giant trees: their
                        // 2 x 2 trunk is placed from one dry column and may stand partly
                        // over the water's edge, with dirt or podzol under the trunk.
                        String structures = structuresIn(level, chunk);
                        BlockState above = chunk.getBlockState(pos.set(x, p.waterY[i] + 1, z));
                        if (!structures.isEmpty()) {
                            covered++;
                            if (coveredNote == null) coveredNote = "water columns covered by structures, e.g. at " + x + " " + p.waterY[i] + " " + z + ": " + structures;
                        } else if (isTree(top) || (above.is(net.minecraft.tags.BlockTags.LOGS) && top.is(net.minecraft.tags.BlockTags.DIRT))) {
                            swampTrees++;
                            if (swampTreeNote == null) swampTreeNote = "e.g. at " + x + " " + p.waterY[i] + " " + z + ", " + top.getBlock();
                        } else if (top.is(Blocks.MOSSY_COBBLESTONE)) {
                            boulders++;
                            if (boulderNote == null) boulderNote = "e.g. at " + x + " " + p.waterY[i] + " " + z;
                        } else {
                            missing++;
                            if (samples.size() < 8) samples.add("no water at " + x + " " + p.waterY[i] + " " + z + " (found " + top.getBlock() + ")");
                        }
                    }
                    if ((p.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0 && p.waterY[i] > level.getSeaLevel()
                        && p.waterY[i] - p.groundY[i] >= 2) {
                        // Informational: may salmon spawn here? (Vanilla never allowed it above sea level.)
                        fishSpots++;
                        BlockPos fp = new BlockPos(x, p.waterY[i] - 1, z);
                        if (net.minecraft.world.entity.SpawnPlacements.isSpawnPositionOk(net.minecraft.world.entity.EntityType.SALMON, level, fp)
                            && net.minecraft.world.entity.SpawnPlacements.checkSpawnRules(net.minecraft.world.entity.EntityType.SALMON, level,
                                net.minecraft.world.entity.EntitySpawnReason.NATURAL, fp, level.getRandom())) fishRule++;
                        // The list natural spawning uses there (biome, plus river mobs in river and lake water).
                        var fishBiomeHolder = level.getBiome(fp);
                        var ambient = net.minecraft.world.entity.MobCategory.WATER_AMBIENT;
                        if (RiverSpawns.withRiverMobs(level, ambient, fp, fishBiomeHolder, fishBiomeHolder.value().getMobSettings().getMobs(ambient)).unwrap()
                            .stream().anyMatch(wt -> wt.value().type() == net.minecraft.world.entity.EntityType.SALMON)) fishBiome++;
                    }
                    if ((p.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0) {
                        // River-biome water must never freeze where the land around does not
                        // (WorldModel.RIVER_BIOME_MAX_ABOVE_SEA): count river-biome surfaces cold enough to freeze.
                        BlockPos tp = new BlockPos(x, p.waterY[i], z);
                        var tb = level.getBiome(tp);
                        riverSurfaces++;
                        if (tb.is(net.minecraft.tags.BiomeTags.IS_RIVER)) {
                            riverBiomeSurfaces++;
                            // A frozen river (cold climate) is meant to freeze; count only rivers
                            // warm enough at sea level that freeze because of their height.
                            if (tb.value().getBaseTemperature() >= 0.15f && !tb.value().warmEnoughToRain(tp, level.getSeaLevel())) {
                                coldRiverBiome++;
                                if (samples.size() < 8) samples.add("river biome cold enough to freeze at " + x + " " + p.waterY[i] + " " + z + " (" + name(tb) + ")");
                            }
                        }
                    }
                    if (p.flow[i] > 0) {
                        // Informational: flowing tops of ramps and step feet as placed
                        // (ice where still water at the same spot would freeze).
                        flowCols++;
                        BlockPos tp = new BlockPos(x, p.waterY[i], z);
                        boolean freezing = !level.getBiome(tp.above()).value().warmEnoughToRain(tp, level.getSeaLevel());
                        if (top.is(Blocks.ICE)) frozenTops++;
                        else if (freezing && top.getFluidState().is(FluidTags.WATER) && chunk.getBlockState(pos.set(x, p.waterY[i] + 1, z)).isAir()) {
                            openColdTops++;
                            if (flowSamples.size() < 4) flowSamples.add("  open flowing top in freezing cold at " + x + " " + p.waterY[i] + " " + z);
                        } else if (top != RiverWater.at(p, i, p.waterY[i])) {
                            flowDiffers++;
                            if (flowSamples.size() < 4) flowSamples.add("  flowing top at " + x + " " + p.waterY[i] + " " + z + " is " + top
                                + ", placed " + RiverWater.at(p, i, p.waterY[i]) + (structuresIn(level, chunk).isEmpty() ? "" : " (structure chunk)"));
                        }
                    }
                    BlockState above = chunk.getBlockState(pos.set(x, p.waterY[i] + 1, z));
                    if (above.getFluidState().is(FluidTags.WATER) && above.getFluidState().isSource()) {
                        overtop++;
                        if (samples.size() < 8) samples.add("water above surface at " + x + " " + (p.waterY[i] + 1) + " " + z);
                    }
                }
                if (p.waterDist[i] < Shield.RADIUS) {
                    // The cave shield near rivers and lakes: no cave air in the protected
                    // layer under the ground (structure pieces may cut it, as in vanilla).
                    shielded++;
                    int wallLow = Shield.prepare(model, p).wallY[i];                    // and the walls beside deep water, down to their foot
                    for (int y = p.groundY[i]; y >= Math.max(chunk.getMinY(), Math.min(p.groundY[i] - 12, wallLow)); y--) {
                        if (!Shield.protects(p, i, y)) continue;
                        if (y >= p.grottoLoY[i] && y <= p.grottoHiY[i]) continue;      // a wave-cut notch: open on purpose
                        if (blasted.contains(BlockPos.asLong(x, y, z))) continue;      // blasted by a waterfall
                        if (chunk.getBlockState(pos.set(x, y, z)).isAir()) {
                            if (structuresIn(level, chunk).isEmpty()) {
                                breached++;
                                if (samples.size() < 8) {
                                    int below = y;
                                    while (below > chunk.getMinY() && chunk.getBlockState(pos.set(x, below, z)).isAir()) below--;
                                    samples.add("cave opens the shielded ground at " + x + " " + y + " " + z + " (air down to y " + (below + 1)
                                        + ", then " + chunk.getBlockState(pos.set(x, below, z)).getBlock() + ")");
                                }
                            }
                            break;
                        }
                    }
                }
                if (p.hasWater(i) && (p.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0 && structuresIn(level, chunk).isEmpty()) {
                    // Still river or lake water above sea level that touches air on one
                    // of its 4 sides (inside this chunk): it would pour out as soon as
                    // the block updates (the user: water falling "through holes").
                    for (int y = Math.max(p.groundY[i] + 1, level.getSeaLevel()); y <= p.poolY[i]; y++) {
                        boolean leak = false;
                        for (int k = 0; k < 4 && !leak; k++) {
                            int nx = x + (k == 0 ? 1 : k == 1 ? -1 : 0), nz = z + (k == 2 ? 1 : k == 3 ? -1 : 0);
                            if ((nx >> 4) != (x >> 4) || (nz >> 4) != (z >> 4)) continue;
                            leak = chunk.getBlockState(pos.set(nx, y, nz)).isAir();
                        }
                        if (leak) {
                            stillLeaks++;
                            if (samples.size() < 8) samples.add("still water beside air at " + x + " " + y + " " + z);
                        }
                    }
                }
                if ((p.flags[i] & ColumnPatch.STACK) != 0) {
                    // Sea stacks: stone through, no sand or sandstone (stoneStacks).
                    stackColumns++;
                    for (int y = p.groundY[i]; y >= level.getSeaLevel() - 16; y--) {
                        BlockState st = chunk.getBlockState(pos.set(x, y, z));
                        if (st.is(Blocks.SAND) || st.is(Blocks.RED_SAND) || st.is(Blocks.SANDSTONE) || st.is(Blocks.RED_SANDSTONE)) { stackSand++; break; }
                    }
                }
                if (p.hasGrotto(i)) {
                    // Grottoes behind falls into the sea (carveGrottoes): every block of
                    // the range open (not a full solid block: plants that features grow
                    // on its floor are fine), unless a structure is there.
                    grottoColumns++;
                    for (int y = p.grottoLoY[i]; y <= p.grottoHiY[i]; y++) {
                        BlockState st = chunk.getBlockState(pos.set(x, y, z));
                        if (!st.isSolidRender() || !structuresIn(level, chunk).isEmpty()) continue;
                        grottoFilled++;
                        if (samples.size() < 8) samples.add("grotto block filled at " + x + " " + y + " " + z + " (" + st.getBlock() + ")");
                        break;
                    }
                }
                if ((p.flags[i] & ColumnPatch.OCEAN) != 0 && p.groundY[i] < p.waterY[i]
                        && name(chunk.getNoiseBiome(x >> 2, p.groundY[i] >> 2, z >> 2)).endsWith("stony_shore")) {
                    // Sea floor in the stony shore: no sand disks (CreekDisks).
                    stonySea++;
                    BlockState floor = chunk.getBlockState(pos.set(x, p.groundY[i], z));
                    if (floor.is(Blocks.SAND) || floor.is(Blocks.RED_SAND) || floor.is(Blocks.SANDSTONE)) stonySeaSand++;
                }
                if (p.coastGuardY[i] <= p.groundY[i]) {
                    // Sand on a coastal cliff (a column 3+ above a neighbour; the
                    // generator's rockCoastCliffs gives such columns rock).
                    if (!p.hasWater(i)) {
                        int low = ResonicChunkGenerator.lowestNeighbourSurface(model, x, z);
                        BlockState topBlock = chunk.getBlockState(pos.set(x, p.groundY[i], z));
                        if (low <= p.groundY[i] - ResonicChunkGenerator.CLIFF_STEP && (topBlock.is(Blocks.SAND) || topBlock.is(Blocks.RED_SAND))) {
                            sandCliffs++;
                            if (samples.size() < 8) samples.add("sand on a coastal cliff at " + x + " " + p.groundY[i] + " " + z);
                        }
                    }
                    // The coast guard (Shield, Coast.guard): no cave air or water in a
                    // beach's, stony shore's or cliff's guarded ground.
                    coastGuarded++;
                    for (int y = p.groundY[i]; y >= Math.max(chunk.getMinY(), p.coastGuardY[i]); y--) {
                        if (y >= p.grottoLoY[i] && y <= p.grottoHiY[i]) continue;          // the hollow itself
                        if (blasted.contains(BlockPos.asLong(x, y, z))) continue;          // blasted by a waterfall
                        BlockState st = chunk.getBlockState(pos.set(x, y, z));
                        if (!st.isAir() && st.getFluidState().isEmpty()) continue;
                        if (structuresIn(level, chunk).isEmpty()) {
                            coastBreached++;
                            if ((p.flags[i] & ColumnPatch.STACK) != 0) stackBreached++;
                            if (samples.size() < 8) {
                                // A dungeon (monster room: cave air, cobblestone walls, a spawner) or a cave?
                                String what = "";
                                for (int dy = -5; dy <= 5 && what.isEmpty(); dy++) for (int dz = -5; dz <= 5 && what.isEmpty(); dz++) for (int dx = -5; dx <= 5; dx++) {
                                    BlockState q = chunk.getBlockState(pos.set(x + dx, y + dy, z + dz));
                                    if (q.is(Blocks.SPAWNER) || q.is(Blocks.MOSSY_COBBLESTONE)) { what = ", a dungeon: " + q.getBlock() + " nearby"; break; }
                                }
                                samples.add("cave opens the coast guard at " + x + " " + y + " " + z + " (" + chunk.getBlockState(pos.set(x, y, z)).getBlock() + what + ")");
                            }
                        }
                        break;
                    }
                }
                if (!p.hasWater(i)) {
                    // Informational: river-cut walls (a dry column 3+ blocks above a carved
                    // neighbour, see ResonicChunkGenerator.soilCarvedWalls). Where the column has
                    // soil under its top, its exposed side should be soil too, not stone.
                    int low = Integer.MAX_VALUE;
                    boolean carved = (p.flags[i] & ColumnPatch.CARVED) != 0;
                    for (int k = 0; k < 4; k++) {
                        int nx = x + (k == 0 ? 1 : k == 1 ? -1 : 0), nz = z + (k == 2 ? 1 : k == 3 ? -1 : 0);
                        ColumnPatch q = model.chunk(nx >> 4, nz >> 4);
                        int j = ((nz & 15) << 4) | (nx & 15);
                        if (!carved && (q.flags[j] & ColumnPatch.CARVED) == 0) continue;
                        low = Math.min(low, q.hasWater(j) ? Math.max(q.waterY[j], q.groundY[j]) : q.groundY[j]);
                    }
                    if (low < p.groundY[i] - 2) {
                        BlockState soil = chunk.getBlockState(pos.set(x, p.groundY[i] - 1, z));
                        if (soil.isSolidRender() && !soil.is(Blocks.STONE) && !soil.is(Blocks.DEEPSLATE)) {
                            wallColumns++;
                            for (int y = p.groundY[i] - 2; y > low; y--) {
                                BlockState s = chunk.getBlockState(pos.set(x, y, z));
                                wallBlocks++;
                                if (s.is(Blocks.STONE) || s.is(Blocks.DEEPSLATE)) wallStone++;
                            }
                        }
                    }
                    // Informational: sand, gravel or clay on dry ground 1-2 and 3-8 blocks from
                    // river or lake water, outside biomes whose ground is sandy anyway: what
                    // disks used to spread around small creeks (see CreekDisks).
                    if (p.waterDist[i] >= 1 && p.waterDist[i] <= 8 && isDiskBlock(chunk.getBlockState(pos.set(x, p.groundY[i], z)))) {
                        String b = name(chunk.getNoiseBiome(x >> 2, p.groundY[i] >> 2, z >> 2));
                        if (!(b.contains("desert") || b.contains("beach") || b.contains("badlands") || b.contains("gravelly")
                            || b.contains("shore") || b.contains("ocean") || b.contains("river"))) {
                            if (p.waterDist[i] <= 2) nearDisk++;
                            else {
                                strayDisk++;
                                if (strayDiskNote == null) strayDiskNote = "e.g. at " + x + " " + p.groundY[i] + " " + z + " in " + b;
                            }
                        }
                    }
                    // Informational: banks level with the water are where cane can grow.
                    if (chunk.getBlockState(pos.set(x, p.groundY[i] + 1, z)).is(Blocks.SUGAR_CANE)) cane++;
                    // Informational: bank columns (dry, next to river or lake water) that got the
                    // river biome, as surface rules see it (blended). Should be few: the land
                    // biome reaches onto the water, not the other way round.
                    if (nextToInlandWater(p, i)) {
                        banks++;
                        if (level.getBiome(pos.set(x, p.groundY[i], z)).is(net.minecraft.tags.BiomeTags.IS_RIVER)) riverBanks++;
                    }
                    if ((p.flags[i] & ColumnPatch.SEALED) != 0 && isWaterish(chunk.getBlockState(pos.set(x + 1, p.groundY[i], z)))
                        && (x & 15) != 15) levelBanks++;
                }
                if ((p.flags[i] & ColumnPatch.SEALED) != 0) {
                    // Informational: plain stone as the top block of a river or lake bed or of
                    // a bank beside the water, by biome (rocky biomes have it anyway).
                    if (chunk.getBlockState(pos.set(x, p.groundY[i], z)).is(Blocks.STONE)) {
                        String b = name(chunk.getNoiseBiome(x >> 2, p.groundY[i] >> 2, z >> 2));
                        String kind = !p.hasWater(i) ? "bank" : p.waterY[i] - p.groundY[i] > 6 ? "bed 7+ deep" : "bed";
                        stoneTops.merge(kind + ((p.flags[i] & ColumnPatch.CARVED) != 0 ? " (cut) in " : " in ") + b, 1, Integer::sum);
                        if (stoneTopNote == null && !(b.contains("stony") || b.contains("peaks") || b.contains("windswept") || b.contains("slopes")))
                            stoneTopNote = "e.g. at " + x + " " + p.groundY[i] + " " + z + " in " + b + (p.hasWater(i) ? ", water up to " + p.waterY[i] : "")
                                + ", below it " + chunk.getBlockState(pos.set(x, p.groundY[i] - 1, z)).getBlock()
                                + ", surface level (vanilla) " + chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG, x & 15, z & 15);
                    }
                    for (int y = Math.max(p.sealBottomY[i], chunk.getMinY()); y <= p.groundY[i]; y++) {
                        if (blasted.contains(BlockPos.asLong(x, y, z))) continue;          // blasted by a waterfall
                        BlockState s = chunk.getBlockState(pos.set(x, y, z));
                        if (s.isAir() || !s.getFluidState().isEmpty()) {
                            // Same rule as for water: structure pieces (mineshafts, villages) win.
                            String structures = structuresIn(level, chunk);
                            if (structures.isEmpty()) {
                                seal++;
                                if (samples.size() < 8) samples.add("seal broken at " + x + " " + y + " " + z + " (found " + s.getBlock() + ")");
                            } else {
                                covered++;
                                if (coveredNote == null) coveredNote = "water or bank columns changed by structures, e.g. at " + x + " " + y + " " + z + ": " + structures;
                            }
                            break;
                        }
                    }
                } else {
                    BlockState g = chunk.getBlockState(pos.set(x, p.groundY[i], z));
                    BlockState a = chunk.getBlockState(pos.set(x, p.groundY[i] + 1, z));
                    if (g.isAir() || a.isSolidRender()) ground++;
                }
            }
        }
        if (coveredNote != null) samples.add(covered + " " + coveredNote);
        if (swampTreeNote != null) samples.add(swampTrees + " water columns hold a tree (vanilla grows swamp trees in water up to 2 deep, and giant trees' 2 x 2 trunks reach over the water's edge), " + swampTreeNote);
        if (boulderNote != null) samples.add(boulders + " water columns hold a mossy boulder (vanilla's forest_rock sinks through water to the bed), " + boulderNote);
        samples.add("stone as the top block of beds and banks: " + (stoneTops.isEmpty() ? "none" : stoneTops + (stoneTopNote == null ? "" : ", " + stoneTopNote)));
        samples.add("biomes found: " + biomesSeen);
        samples.add("sand, gravel or clay (not in sandy biomes): in river and lake beds " + bedDisk + "; on dry ground 1-2 blocks from the water "
            + nearDisk + ", 3-8 blocks " + strayDisk + (strayDiskNote == null ? "" : ", " + strayDiskNote));
        samples.add("bank blocks level with water on their east side: " + levelBanks + "; sugar cane plants: " + cane);
        samples.add("flowing water tops (ramps, step feet): " + flowCols + ", frozen to ice " + frozenTops
            + ", left open although cold enough to freeze " + openColdTops + ", otherwise not as intended " + flowDiffers);
        samples.addAll(flowSamples);
        samples.add("river/lake water above sea level, 2+ deep: " + fishSpots + " spots; salmon spawn rule allows " + fishRule
            + ", spawn list has salmon at " + fishBiome);
        samples.add("river/lake surface columns: " + riverSurfaces + ", with the river biome " + riverBiomeSurfaces
            + ", of those cold enough to freeze " + coldRiverBiome + "; bank columns " + banks + ", with the river biome " + riverBanks);
        samples.add("columns within " + Shield.RADIUS + " blocks of water: " + shielded + ", where a cave opens the shielded ground: " + breached);
        samples.add("coast-guarded columns (beaches, stony shores, cliffs): " + coastGuarded + ", where a cave opens the guarded ground: " + coastBreached
            + "; sand on top of a coastal cliff column: " + sandCliffs);
        samples.add("waterfalls within 1024 blocks, nearest first: " + (fallNote.length() == 0 ? "none" : fallNote));
        samples.add("blocks blasted by waterfalls: " + blastBlocks + ", of them solid again: " + blastRefilled + "; wave-cut notch columns: " + grottoColumns + ", of them with a filled block: " + grottoFilled
            + "; stony shore sea floor columns: " + stonySea + ", with sand on top (informational): " + stonySeaSand
            + "; still river/lake water beside air (would pour out): " + stillLeaks);
        samples.add("sea stack columns: " + stackColumns + ", where a cave opens them: " + stackBreached + ", with sand or sandstone: " + stackSand);
        if (tickLava) {
            // Vanilla's own test: every lava block gets the fluid tick a block update would
            // give it. Settled lava changes nothing; count the blocks that did change.
            // (Only in the throwaway self-check world: it really ticks the lava.)
            java.util.LinkedHashMap<Long, BlockState> before = new java.util.LinkedHashMap<>();
            List<BlockPos> lavaBlocks = new ArrayList<>();
            for (int[] c : chosen) {
                ColumnPatch p = model.chunk(c[0], c[1]);
                for (int i = 0; i < 256; i++) {
                    if (!p.hasLava(i)) continue;
                    int x = (c[0] << 4) + (i & 15), z = (c[1] << 4) + (i >> 4);
                    for (int y = p.groundY[i] + 1; y <= p.lavaY[i] + 1; y++) {
                        BlockPos b = new BlockPos(x, y, z);
                        if (y <= p.lavaY[i]) lavaBlocks.add(b);
                        for (BlockPos q : new BlockPos[] {b, b.east(), b.west(), b.north(), b.south(), b.below()}) before.putIfAbsent(q.asLong(), level.getBlockState(q));
                    }
                }
            }
            for (BlockPos b : lavaBlocks) {
                BlockState s = level.getBlockState(b);
                if (s.getFluidState().is(FluidTags.LAVA)) s.getFluidState().tick(level, b, s);
            }
            for (var e : before.entrySet()) {
                BlockState now = level.getBlockState(BlockPos.of(e.getKey()));
                if (now != e.getValue()) {
                    lavaUnsettled++;
                    if (unsettledNote == null) unsettledNote = BlockPos.of(e.getKey()).toShortString() + ": " + e.getValue() + " -> " + now;
                }
            }
            // Control: a lone source in the air must spread when ticked, or the test proves nothing.
            BlockPos ctl = new BlockPos(chosen.get(0)[0] << 4, level.getMaxY() - 8, chosen.get(0)[1] << 4);
            level.setBlock(ctl, Blocks.LAVA.defaultBlockState(), 2);
            level.getFluidState(ctl).tick(level, ctl, level.getBlockState(ctl));
            int spread = 0;
            for (BlockPos q : new BlockPos[] {ctl.east(), ctl.west(), ctl.north(), ctl.south(), ctl.below()}) if (level.getBlockState(q).is(Blocks.LAVA)) { spread++; level.setBlock(q, Blocks.AIR.defaultBlockState(), 2); }
            level.setBlock(ctl, Blocks.AIR.defaultBlockState(), 2);
            samples.add("lava fluid tick test: " + lavaBlocks.size() + " lava blocks ticked, blocks changed " + lavaUnsettled + (unsettledNote == null ? "" : " (e.g. " + unsettledNote + ")")
                + "; control source in the air spread to " + spread + " blocks");
        }
        samples.add("lava columns: " + lavaColumns + " (" + lavaSteps + " with a flowing top), missing lava " + lavaMissing + ", sources beside air or water " + lavaOpen
            + ", blocks that burn within 3 of it " + lavaFlammable + (burnNote == null ? "" : " (" + burnNote + ")") + "; conduit blocks " + pipeBlocks + ", missing " + pipeMissing + ", open " + pipeOpen + "; tunnel blocks " + tunnelBlocks + ", missing " + tunnelMissing + ", open " + tunnelOpen + "; magma on the sea floor " + seaMagma + ", with a bubble column over it " + seaMagmaBubbles + "; rift lava blocks " + riftLava + ", missing " + riftLavaMissing + ", open " + riftLavaOpen + "; lava stream columns kept free of snow " + noSnowColumns + ", with snow " + noSnowSnowy + (lavaNote == null ? "" : ", " + lavaNote));
        samples.add("river-cut walls with soil on top: " + wallColumns + " columns, " + wallBlocks + " side blocks, of them still stone " + wallStone);
        return new Result(chosen.size(), columns, wetColumns, missing, overtop, seal, biomeWrong, ground, samples);
    }

    /** True if a dry column has river or lake water beside it (4 neighbours inside the same chunk). */
    private static boolean nextToInlandWater(ColumnPatch p, int i) {
        int x = i & 15, z = i >> 4;
        for (int k = 0; k < 4; k++) {
            int nx = x + (k == 0 ? 1 : k == 1 ? -1 : 0), nz = z + (k == 2 ? 1 : k == 3 ? -1 : 0);
            if (nx < 0 || nz < 0 || nx > 15 || nz > 15) continue;
            int j = (nz << 4) | nx;
            if (p.hasWater(j) && (p.flags[j] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) != 0) return true;
        }
        return false;
    }

    private static String name(net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> biome) {
        return biome.unwrapKey().map(key -> key.identifier().toString()).orElse("?");
    }

    /**
     * Biome census: asks the biome source (no chunks are generated) for the
     * surface biome on a grid and reports each biome's share of the LAND
     * (everything that is not an ocean biome), plus how the land spreads over
     * vanilla's 5 x 5 temperature / humidity bins. This is the measuring tool
     * for tuning WorldModel.climate. Radius 12288 covers 3 x 3 regions at xz
     * scale 1, about one full north-south climate period.
     */
    public static List<String> census(ServerLevel level, WorldModel model, int centerX, int centerZ, int radius, int step) {
        var source = level.getChunkSource().getGenerator().getBiomeSource();
        var sampler = level.getChunkSource().randomState().sampler();
        java.util.Map<String, Integer> count = new java.util.HashMap<>();
        int[][] bins = new int[5][5];
        int[][] shape = new int[20][7];     // [slice * 4 + continentalness class][erosion bin]
        int total = 0, land = 0;
        for (int z = centerZ - radius; z <= centerZ + radius; z += step) {
            for (int x = centerX - radius; x <= centerX + radius; x += step) {
                ColumnPatch p = model.chunk(x >> 4, z >> 4);
                int i = ((z & 15) << 4) | (x & 15);
                int y = p.surfaceY(i);
                String id = name(source.getNoiseBiome(x >> 2, y >> 2, z >> 2, sampler));
                total++;
                if (id.contains("ocean")) continue;
                land++;
                count.merge(id, 1, Integer::sum);
                WorldModel.ClimateSample c = model.gameClimate((x >> 2) << 2, (z >> 2) << 2);
                int t = c.temperature < -0.45 ? 0 : c.temperature < -0.15 ? 1 : c.temperature < 0.2 ? 2 : c.temperature < 0.55 ? 3 : 4;
                int h = c.humidity < -0.35 ? 0 : c.humidity < -0.1 ? 1 : c.humidity < 0.1 ? 2 : c.humidity < 0.3 ? 3 : 4;
                bins[t][h]++;
                double k = c.continentalness, e = c.erosion, w = Math.abs(c.weirdness);
                int kc = k < -0.11 ? 0 : k < 0.03 ? 1 : k < 0.3 ? 2 : 3;
                int ec = e < -0.78 ? 0 : e < -0.375 ? 1 : e < -0.2225 ? 2 : e < 0.05 ? 3 : e < 0.45 ? 4 : e < 0.55 ? 5 : 6;
                int sc = w < 0.05 ? 0 : w < 0.267 ? 1 : w < 0.4 ? 2 : w < 0.567 ? 3 : 4;
                shape[sc * 4 + kc][ec]++;
            }
        }
        List<String> out = new ArrayList<>();
        final int landCount = Math.max(1, land);
        out.add(String.format("biome census: %d samples every %d blocks, %.1f%% land", total, step, 100.0 * land / Math.max(1, total)));
        count.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
            .forEach(e -> out.add(String.format("  %5.1f%%  %s", 100.0 * e.getValue() / landCount, e.getKey())));
        out.add("  land by temperature bin (rows, frozen..hot) and humidity bin (columns, arid..soaked), %:");
        for (int t = 0; t < 5; t++) {
            StringBuilder sb = new StringBuilder("   ");
            for (int h = 0; h < 5; h++) sb.append(String.format("%6.1f", 100.0 * bins[t][h] / landCount));
            out.add(sb.toString());
        }
        out.add("  land by slice / continentalness (rows) and erosion bin 0..6 (columns), %:");
        String[] slices = {"valley", "low", "mid", "high", "peaks"}, conts = {"coast", "near", "mid", "far"};
        for (int s = 0; s < 5; s++) {
            for (int k = 0; k < 4; k++) {
                int sum = 0;
                StringBuilder sb = new StringBuilder(String.format("   %-6s %-5s", slices[s], conts[k]));
                for (int e = 0; e < 7; e++) { sb.append(String.format("%6.1f", 100.0 * shape[s * 4 + k][e] / landCount)); sum += shape[s * 4 + k][e]; }
                if (sum > 0) out.add(sb.toString());
            }
        }
        return out;
    }

    /** Names of structures whose pieces may touch this chunk ("" if none). */
    private static String structuresIn(ServerLevel level, ChunkAccess chunk) {
        var registry = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE);
        StringBuilder sb = new StringBuilder();
        chunk.getAllReferences().forEach((structure, refs) -> {
            if (refs.isEmpty()) return;
            var key = registry.getKey(structure);
            sb.append(sb.length() == 0 ? "" : ", ").append(key == null ? "?" : key.getPath());
        });
        return sb.toString();
    }

    private static boolean isWaterish(BlockState s) {
        return s.getFluidState().is(FluidTags.WATER) || s.is(Blocks.ICE) || s.is(Blocks.PACKED_ICE) || s.is(Blocks.BLUE_ICE);
    }

    /** What sand, gravel and clay disks (vanilla's disk features) leave. */
    private static boolean isDiskBlock(BlockState s) {
        return s.is(Blocks.SAND) || s.is(Blocks.GRAVEL) || s.is(Blocks.CLAY);
    }

    /** A tree's trunk, leaves or roots. */
    private static boolean isTree(BlockState s) {
        return s.is(net.minecraft.tags.BlockTags.LOGS) || s.is(net.minecraft.tags.BlockTags.LEAVES)
            || s.is(Blocks.MANGROVE_ROOTS) || s.is(Blocks.MUDDY_MANGROVE_ROOTS);
    }

    public static void log(Result r) {
        if (r.ok()) Resonic.LOGGER.info("Resonic self-check PASSED: {}", r.summary());
        else Resonic.LOGGER.error("Resonic self-check FAILED: {}", r.summary());
        for (String s : r.samples()) Resonic.LOGGER.warn("  {}", s);
        Resonic.LOGGER.info("  surface structures built so far: {}, of them in a river or lake: {} (moved aside {}, left where they were {})",
            StructureMover.CHECKED.get(), StructureMover.WET.get(), StructureMover.MOVED.get(), StructureMover.LEFT.get());
    }
}
