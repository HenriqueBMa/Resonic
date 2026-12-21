package dev.resonic.mixin;

import dev.resonic.world.VillageSites;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Villages move off steep ground to the nearest flat chunk of their own
 * placement square (VillageSites). Only the villages structure set, only in
 * Resonic worlds with flat_villages; everything else runs vanilla's code.
 */
@Mixin(RandomSpreadStructurePlacement.class)
abstract class RandomSpreadPlacementMixin {
    /** Where chunks are generated: is (x, z) the square's structure chunk? */
    @Inject(method = "isPlacementChunk", at = @At("HEAD"), cancellable = true)
    private void resonic$flatVillages(ChunkGeneratorStructureState state, int x, int z, CallbackInfoReturnable<Boolean> cir) {
        ChunkPos c = VillageSites.site((RandomSpreadStructurePlacement) (Object) this, state, x, z);
        if (c != null) cir.setReturnValue(c.x == x && c.z == z);
    }

    /** For /locate and explorer maps (they ask this directly), once a state has been seen. */
    @Inject(method = "getPotentialStructureChunk", at = @At("HEAD"), cancellable = true)
    private void resonic$flatVillagesLocate(long seed, int x, int z, CallbackInfoReturnable<ChunkPos> cir) {
        ChunkPos c = VillageSites.site((RandomSpreadStructurePlacement) (Object) this, null, x, z);
        if (c != null) cir.setReturnValue(c);
    }
}
