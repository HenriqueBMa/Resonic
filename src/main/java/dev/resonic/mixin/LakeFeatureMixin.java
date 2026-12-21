package dev.resonic.mixin;

import dev.resonic.world.ResonicChunkGenerator;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.LakeFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * No lava lake in or next to a chunk that belongs to a village (one its
 * pieces' bounds reach, so its structure references name a village), in
 * Resonic worlds (the user, 2026-11-27: "dont place village houses near lava
 * pools"). Lakes come before structures in a chunk, so the village's
 * references are already there. Water lakes are left alone.
 * Rejected: moving the village instead (its site is chosen long before any
 * lake, from the terrain model alone).
 */
@Mixin(LakeFeature.class)
abstract class LakeFeatureMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void resonic$noLavaByVillages(FeaturePlaceContext<LakeFeature.Configuration> context, CallbackInfoReturnable<Boolean> cir) {
        var level = context.level();
        if (ResonicChunkGenerator.modelOf(level.getLevel().getChunkSource().randomState()) == null) return;
        // A fresh random: the feature's own must not be drawn from here.
        var fluid = context.config().fluid().getState(RandomSource.create(0L), context.origin());
        if (!fluid.getFluidState().is(FluidTags.LAVA)) return;
        var structures = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        int cx = context.origin().getX() >> 4, cz = context.origin().getZ() >> 4;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (!level.hasChunk(cx + dx, cz + dz)) continue;
                for (var s : level.getChunk(cx + dx, cz + dz).getAllReferences().entrySet()) {
                    if (s.getValue().isEmpty()) continue;
                    var id = structures.getKey(s.getKey());
                    if (id != null && id.getPath().startsWith("village")) { cir.setReturnValue(false); return; }
                }
            }
        }
    }
}
