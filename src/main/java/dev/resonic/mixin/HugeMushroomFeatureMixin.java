package dev.resonic.mixin;

import dev.resonic.world.VillageBridges;
import net.minecraft.world.level.levelgen.feature.AbstractHugeMushroomFeature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.HugeMushroomFeatureConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Huge mushrooms kept off village ways, as trees are (TreeFeatureMixin,
 * VillageBridges.onVillageWay; the user, 2026-11-28: "remove mushrooms as
 * well"): one rooted on a village way is not placed.
 */
@Mixin(AbstractHugeMushroomFeature.class)
abstract class HugeMushroomFeatureMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void resonic$noHugeMushroomsOnVillageWays(FeaturePlaceContext<HugeMushroomFeatureConfiguration> context, CallbackInfoReturnable<Boolean> cir) {
        if (VillageBridges.onVillageWay(context.level(), context.origin())) cir.setReturnValue(false);
    }
}
