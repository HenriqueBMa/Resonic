package dev.resonic.mixin;

import dev.resonic.world.VillageSites;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Fewer villages in Resonic worlds, as few as vanilla has (VillageSites.thinned):
 * vanilla's own frequency test, which generation, /locate and structure checks
 * all ask, so none of them sees a village that is not there.
 */
@Mixin(StructurePlacement.class)
abstract class StructurePlacementMixin {
    @Inject(method = "applyAdditionalChunkRestrictions", at = @At("HEAD"), cancellable = true)
    private void resonic$fewerVillages(int x, int z, long seed, CallbackInfoReturnable<Boolean> cir) {
        if (VillageSites.thinned((StructurePlacement) (Object) this, x, z, seed)) cir.setReturnValue(false);
    }
}
