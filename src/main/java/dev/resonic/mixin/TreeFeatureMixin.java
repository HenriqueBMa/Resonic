package dev.resonic.mixin;

import dev.resonic.world.VillageBridges;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Trees kept off village ways. Resonic worlds only.
 *  - No tree with its trunk within 2 blocks of a village bridge
 *    (VillageBridges.noTreeAt; WorldSettings.villageBridges).
 *  - No tree with dirt path within PATH_CLEAR blocks of its trunk, at its
 *    ground or a block above or below (WorldSettings.villageInteriors; the
 *    user, 2026-11-27: "remove trees from paths, they keep spawning right in
 *    the middle of them"). Village streets mix grass (plains) or podzol and
 *    coarse dirt (taiga) into their path, and trees root on those; villages
 *    run after the terrain but before trees, so the path is there to see.
 *    Rejected: keeping trees out of street pieces' whole boxes (taiga ones are
 *    16 wide, far wider than their path: it would clear groves round them).
 * The check is VillageBridges.onVillageWay, shared with mushrooms (MushroomFeatureMixin).
 *  - No tree on or beside today's glaciers (GlacierIce.nearIce; the user,
 *    2026-12-11: the moving ice would have destroyed the trees).
 */
@Mixin(TreeFeature.class)
abstract class TreeFeatureMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void resonic$noTreesOnVillageWays(FeaturePlaceContext<TreeConfiguration> context, CallbackInfoReturnable<Boolean> cir) {
        if (VillageBridges.onVillageWay(context.level(), context.origin())) { cir.setReturnValue(false); return; }
        var model = dev.resonic.world.ResonicChunkGenerator.modelOf(context.level().getLevel().getChunkSource().randomState());
        if (model != null && model.settings.glaciers
            && core.terrain.GlacierIce.nearIce(model, context.origin().getX(), context.origin().getZ(), GLACIER_CLEAR)) cir.setReturnValue(false);
    }

    /** No tree with its trunk within this many blocks of glacier ice (its crown would hang over the ice). */
    private static final int GLACIER_CLEAR = 6;
}
