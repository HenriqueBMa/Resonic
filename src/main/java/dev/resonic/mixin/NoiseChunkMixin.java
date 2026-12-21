package dev.resonic.mixin;

import core.terrain.WorldModel;
import dev.resonic.world.ResonicChunkGenerator;
import dev.resonic.world.SurfaceWaterAquifer;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces a NoiseChunk's aquifer with SurfaceWaterAquifer when the chunk
 * belongs to a Resonic world. The block-state rule built in the constructor
 * reads the field each time it runs, so swapping the field afterwards is
 * enough; carvers get it through NoiseChunk.aquifer().
 */
@Mixin(NoiseChunk.class)
abstract class NoiseChunkMixin {
    @Shadow @Final @Mutable private Aquifer aquifer;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void resonic$wrapAquifer(int cellCountXZ, RandomState randomState, int x, int z,
                                     net.minecraft.world.level.levelgen.NoiseSettings noiseSettings,
                                     net.minecraft.world.level.levelgen.DensityFunctions.BeardifierOrMarker beardifier,
                                     net.minecraft.world.level.levelgen.NoiseGeneratorSettings settings,
                                     Aquifer.FluidPicker fluidPicker,
                                     net.minecraft.world.level.levelgen.blending.Blender blender, CallbackInfo ci) {
        WorldModel model = ResonicChunkGenerator.modelOf(randomState);
        if (model != null) this.aquifer = new SurfaceWaterAquifer(this.aquifer, model);
    }
}
