package dev.resonic.mixin;

import dev.resonic.world.CreekDisks;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.feature.DiskFeature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.DiskConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Sand, gravel and clay disks stay in creeks (see CreekDisks). place() looks
 * at the disk's start once; placeColumn(), called for every column of its
 * circle, skips the columns the rule leaves out. The rule travels from one to
 * the other in a ThreadLocal: features are placed on several worldgen threads.
 */
@Mixin(DiskFeature.class)
abstract class DiskFeatureMixin {
    private static final ThreadLocal<CreekDisks.Disk> RESONIC_DISK = new ThreadLocal<>();

    @Inject(method = "place", at = @At("HEAD"))
    private void resonic$begin(FeaturePlaceContext<DiskConfiguration> context, CallbackInfoReturnable<Boolean> cir) {
        RESONIC_DISK.set(CreekDisks.begin(context.level(), context.origin(), context.config()));
    }

    @Inject(method = "place", at = @At("RETURN"))
    private void resonic$end(FeaturePlaceContext<DiskConfiguration> context, CallbackInfoReturnable<Boolean> cir) {
        RESONIC_DISK.remove();
    }

    @Inject(method = "placeColumn", at = @At("HEAD"), cancellable = true)
    private void resonic$onlyNearWater(DiskConfiguration config, WorldGenLevel level, RandomSource random, int top, int bottom,
                                       BlockPos.MutableBlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        CreekDisks.Disk disk = RESONIC_DISK.get();
        if (disk != null && !disk.allows(pos.getX(), top, pos.getZ())) cir.setReturnValue(false);
    }
}
