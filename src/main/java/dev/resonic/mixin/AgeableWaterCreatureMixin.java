package dev.resonic.mixin;

import dev.resonic.world.RiverSpawns;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.AgeableWaterCreature;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Squid spawn in the upper water of Resonic rivers and lakes too. See RiverSpawns. */
@Mixin(AgeableWaterCreature.class)
abstract class AgeableWaterCreatureMixin {
    @Inject(method = "checkSurfaceAgeableWaterCreatureSpawnRules", at = @At("HEAD"), cancellable = true)
    private static void resonic$riverSquid(EntityType<? extends AgeableWaterCreature> type, LevelAccessor level, EntitySpawnReason reason,
                                           BlockPos pos, RandomSource random, CallbackInfoReturnable<Boolean> cir) {
        if (RiverSpawns.surfaceWater(level, pos)) cir.setReturnValue(true);
    }
}
