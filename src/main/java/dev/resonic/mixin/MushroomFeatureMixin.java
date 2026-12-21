package dev.resonic.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.resonic.world.VillageBridges;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.SimpleBlockFeature;
import net.minecraft.world.level.levelgen.feature.configurations.SimpleBlockConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Small mushrooms kept off village ways, as trees are (TreeFeatureMixin; the
 * user, 2026-11-28: "remove mushrooms as well"). Vanilla's mushroom patches
 * place each mushroom with SimpleBlockFeature; its "can the block survive
 * here" check is wrapped: a brown or red mushroom on a village way
 * (VillageBridges.onVillageWay) counts as unable to, so it is not placed.
 * The block is picked first as vanilla does, so the world's other random draws
 * are unchanged. Huge mushrooms: HugeMushroomFeatureMixin.
 * Rejected: refusing every single-block plant there (grass and flowers on a
 * village's edges are vanilla's own look).
 */
@Mixin(SimpleBlockFeature.class)
abstract class MushroomFeatureMixin {
    @WrapOperation(method = "place", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/block/state/BlockState;canSurvive(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;)Z"))
    private boolean resonic$noMushroomsOnVillageWays(BlockState state, LevelReader level, BlockPos pos, Operation<Boolean> original,
                                                     @Local(argsOnly = true) FeaturePlaceContext<SimpleBlockConfiguration> context) {
        if ((state.is(Blocks.BROWN_MUSHROOM) || state.is(Blocks.RED_MUSHROOM)) && VillageBridges.onVillageWay(context.level(), pos)) return false;
        return original.call(state, level, pos);
    }
}
