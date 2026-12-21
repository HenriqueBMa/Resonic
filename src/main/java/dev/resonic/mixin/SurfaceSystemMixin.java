package dev.resonic.mixin;

import core.terrain.WorldModel;
import core.util.Noise;
import dev.resonic.world.PillarContext;
import dev.resonic.world.ResonicChunkGenerator;
import net.minecraft.core.Registry;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eroded badlands' pillars measured from the ground (the user, 2026-12-07:
 * "can u put more pillars in eroded badlands?"). Vanilla raises each pillar
 * to 64 + its noise shape, a fixed height just over sea level, and builds it
 * only where that is above the ground; its eroded badlands lie at about
 * 65 .. 75, so the pillars stand. Resonic's lie higher (badlands ground is
 * hills), and nearly every pillar ended under the surface. Here, in Resonic
 * worlds, the same shape stands on the column's own ground less PILLAR_SINK
 * (about vanilla's 6 to 7, a little less for more pillars). Other worlds run
 * vanilla's code.
 */
@Mixin(SurfaceSystem.class)
abstract class SurfaceSystemMixin {
    /** Pillars start this many blocks under the column's ground (vanilla's 64 is about 6 under its eroded badlands). */
    @Unique private static final int PILLAR_SINK = 4;
    /**
     * Near rivers pillars are POOR_KEEP as many (the user, 2026-12-14: "make them 5x rarer around rivers
     * (down where the river runs)"): within RIVER_NEAR blocks of a river's or lake's water, fading out
     * by RIVER_FAR, they stand only where a coarse noise (POOR_SIZE blocks) is in its top fifth, and
     * shrink away towards that patch's edge rather than being cut through.
     */
    @Unique private static final double RIVER_NEAR = 24, RIVER_FAR = 48, POOR_SIZE = 48, POOR_LO = 0.33, POOR_HI = 0.46, POOR_SINK = 2.0;
    /** No pillars on volcanoes younger than this (the user, 2026-12-14: "dont put the pillars on any volcano with age <0.9"). */
    @Unique private static final double VOLCANO_AGE = 0.9;
    @Unique private static final ThreadLocal<PillarContext> RESONIC = new ThreadLocal<>();

    @Shadow @Final private BlockState defaultBlock;
    @Shadow @Final private NormalNoise badlandsPillarNoise;
    @Shadow @Final private NormalNoise badlandsPillarRoofNoise;
    @Shadow @Final private NormalNoise badlandsSurfaceNoise;

    @Inject(method = "buildSurface", at = @At("HEAD"))
    private void resonic$markWorld(RandomState randomState, BiomeManager biomeManager, Registry<Biome> registry, boolean bl, WorldGenerationContext ctx,
                                   ChunkAccess chunk, NoiseChunk noiseChunk, SurfaceRules.RuleSource rules, CallbackInfo ci) {
        WorldModel m = ResonicChunkGenerator.modelOf(randomState);
        if (m == null) { RESONIC.remove(); return; }
        int cx = chunk.getPos().x, cz = chunk.getPos().z;
        RESONIC.set(new PillarContext(m.chunk(cx, cz), m.youngVolcanoColumns(cx, cz, VOLCANO_AGE), m.seed));
    }

    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void resonic$unmarkWorld(RandomState randomState, BiomeManager biomeManager, Registry<Biome> registry, boolean bl, WorldGenerationContext ctx,
                                     ChunkAccess chunk, NoiseChunk noiseChunk, SurfaceRules.RuleSource rules, CallbackInfo ci) {
        RESONIC.remove();
    }

    @Inject(method = "erodedBadlandsExtension", at = @At("HEAD"), cancellable = true)
    private void resonic$pillarsFromGround(BlockColumn column, int x, int z, int surface, LevelHeightAccessor height, CallbackInfo ci) {
        PillarContext c = RESONIC.get();
        if (c == null) return;
        ci.cancel();
        int i = c.patch().index(x, z);
        if (c.young() != null && c.young()[((z & 15) << 4) | (x & 15)]) return;
        double sink = 0;
        double near = 1 - Noise.smoothstep(RIVER_NEAR, RIVER_FAR, c.patch().waterDist[i]);
        if (near > 0) sink = near * POOR_SINK * (1 - Noise.smoothstep(POOR_LO, POOR_HI, Noise.simplex(c.seed() ^ 0x50494C4CL, x / POOR_SIZE, z / POOR_SIZE)));
        double e = Math.min(Math.abs(badlandsSurfaceNoise.getValue(x, 0.0, z) * 8.25), (badlandsPillarNoise.getValue(x * 0.2, 0.0, z * 0.2) - sink) * 15.0);
        if (e <= 0.0) return;
        double roof = Math.abs(badlandsPillarRoofNoise.getValue(x * 0.75, 0.0, z * 0.75) * 1.5);
        int top = Mth.floor(surface - PILLAR_SINK + Math.min(e * e * 2.5, Math.ceil(roof * 50.0) + 24.0));
        if (surface > top) return;
        for (int y = top; y >= height.getMinY(); y--) {
            BlockState s = column.getBlock(y);
            if (s.is(defaultBlock.getBlock())) break;
            if (s.is(Blocks.WATER)) return;
        }
        // Laid as the clay bands themselves, not as stone for the surface rules to dress: near a
        // biome's edge the rules (whose biome is picked per block, fuzzily) turned parts of a pillar
        // to sand, dirt or bare stone (the user, 2026-12-07: "the pillars are bringing sand/dirt/stone
        // up, it should all be terracota").
        for (int y = top; y >= height.getMinY() && column.getBlock(y).isAir(); y--) column.setBlock(y, getBand(x, y, z));
    }

    @Shadow protected abstract BlockState getBand(int x, int y, int z);
}
