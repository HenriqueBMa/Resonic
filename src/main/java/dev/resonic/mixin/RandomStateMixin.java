package dev.resonic.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.resonic.world.ResonicBinding;
import net.minecraft.core.HolderGetter;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.spongepowered.asm.mixin.Mixin;

/**
 * The only mixin. Density functions are decoded from JSON without a seed;
 * vanilla hands them seeded state inside RandomState's constructor by mapping
 * a visitor over the router. We publish the seed for the duration of that
 * call so ResonicDensity.mapAll can bind itself to the right WorldModel.
 *
 * The other create(...) overload delegates to this one.
 */
@Mixin(RandomState.class)
abstract class RandomStateMixin {
    @WrapMethod(method = "create(Lnet/minecraft/world/level/levelgen/NoiseGeneratorSettings;Lnet/minecraft/core/HolderGetter;J)Lnet/minecraft/world/level/levelgen/RandomState;")
    private static RandomState resonic$bind(NoiseGeneratorSettings settings, HolderGetter<NormalNoise.NoiseParameters> noises,
                                            long seed, Operation<RandomState> original) {
        ResonicBinding.push(seed, settings.noiseSettings().minY(), settings.noiseSettings().height());
        try {
            return original.call(settings, noises, seed);
        } finally {
            ResonicBinding.pop();
        }
    }
}
