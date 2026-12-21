package dev.resonic.mixin;

import dev.resonic.world.RiverSpawns;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.fish.WaterAnimal;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Fish spawn in the upper water of Resonic rivers and lakes too. See RiverSpawns. */
@Mixin(WaterAnimal.class)
abstract class WaterAnimalMixin {
    @Inject(method = "checkSurfaceWaterAnimalSpawnRules", at = @At("HEAD"), cancellable = true)
    private static void resonic$riverFish(EntityType<? extends WaterAnimal> type, LevelAccessor level, EntitySpawnReason reason,
                                          BlockPos pos, RandomSource random, CallbackInfoReturnable<Boolean> cir) {
        if (RiverSpawns.surfaceWater(level, pos)) cir.setReturnValue(true);
    }
}
