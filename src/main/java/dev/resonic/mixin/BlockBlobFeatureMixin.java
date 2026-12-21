package dev.resonic.mixin;

import dev.resonic.world.VillageBridges;
import net.minecraft.world.level.levelgen.feature.BlockBlobFeature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.BlockStateConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Old-growth taiga's mossy cobblestone boulders (forest_rock) kept off village
 * streets, as trees and mushrooms are kept off village ways (the user,
 * 2026-12-07: "growth taiga mossy cobblestone still appear in village paths").
 * Vanilla has no villages in old-growth taiga, so the two never met there.
 * Boulders are placed before the village (local modifications come before
 * surface structures), so the streets are looked up from the village's
 * structure start (VillageBridges.nearVillageStreet), not from dirt path.
 * Nor in rivers, lakes or the sea: none with water within BOULDER_CLEAR of its middle.
 */
@Mixin(BlockBlobFeature.class)
abstract class BlockBlobFeatureMixin {
    /** A boulder is up to about 3 blocks across: none whose middle is this close to a street. */
    private static final int BOULDER_CLEAR = 3;

    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void resonic$noBouldersOnVillageStreets(FeaturePlaceContext<BlockStateConfiguration> context, CallbackInfoReturnable<Boolean> cir) {
        if (VillageBridges.nearVillageStreet(context.level(), context.origin(), BOULDER_CLEAR)
            || VillageBridges.onVillageWay(context.level(), context.origin())) { cir.setReturnValue(false); return; }
        // None in the water (the user, 2026-12-12: "mossy cobblestone should be shifted away from the center of
        // rivers, or removed"): the boulder sinks through the water to the bed, a heap in the middle of the stream.
        var model = dev.resonic.world.ResonicChunkGenerator.modelOf(context.level().getLevel().getChunkSource().randomState());
        if (model == null) return;
        int x0 = context.origin().getX(), z0 = context.origin().getZ();
        for (int z = z0 - BOULDER_CLEAR; z <= z0 + BOULDER_CLEAR; z++) for (int x = x0 - BOULDER_CLEAR; x <= x0 + BOULDER_CLEAR; x++) {
            core.rivers.ColumnPatch p = model.chunk(x >> 4, z >> 4);
            if (p.hasWater(p.index(x, z))) { cir.setReturnValue(false); return; }
        }
    }
}
