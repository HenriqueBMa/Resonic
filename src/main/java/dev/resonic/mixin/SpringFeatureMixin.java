package dev.resonic.mixin;

import core.terrain.WorldModel;
import dev.resonic.world.ResonicChunkGenerator;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.SpringFeature;
import net.minecraft.world.level.levelgen.feature.configurations.SpringConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * No water or lava springs (vanilla's spring_water, spring_lava and their
 * frozen and nether-free variants: a single fluid source set into a rock
 * wall) anywhere in Resonic worlds (the user, 2026-11-27: "remove water and
 * lava sources from terrain"). Until then only those on coastal cliffs and
 * in the grottoes behind waterfalls were left out (Shield.springBlocked,
 * still used by the self-check's reasoning). Springs are decoration, so
 * leaving them out of new chunks of an old world breaks nothing: no flag.
 */
@Mixin(SpringFeature.class)
abstract class SpringFeatureMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void resonic$noSprings(FeaturePlaceContext<SpringConfiguration> context, CallbackInfoReturnable<Boolean> cir) {
        WorldModel model = ResonicChunkGenerator.modelOf(context.level().getLevel().getChunkSource().randomState());
        if (model != null) cir.setReturnValue(false);
    }
}
