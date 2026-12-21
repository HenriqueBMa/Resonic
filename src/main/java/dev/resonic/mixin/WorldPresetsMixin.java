package dev.resonic.mixin;

import dev.resonic.Resonic;
import dev.resonic.world.ResonicChunkGenerator;
import java.util.Optional;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Re-Create keeps a Resonic world Resonic (the user, 2026-11-19). Vanilla's
 * "Re-Create" asks WorldPresets.fromSettings which preset the old world was
 * made with; that only knows vanilla's presets, and the Resonic generator
 * (a NoiseBasedChunkGenerator) came back as the default one, so the new
 * world was a vanilla world. Here a Resonic overworld answers with the
 * Resonic world type (resonic:y1, the one shown in the list; the hidden
 * height tiers are picked by its Customize screen). The create screen only
 * shows that type and keeps the old world's dimensions, so its settings
 * (height tier, scales, land type) carry over as they were.
 */
@Mixin(WorldPresets.class)
abstract class WorldPresetsMixin {
    private static final ResourceKey<WorldPreset> RESONIC = ResourceKey.create(Registries.WORLD_PRESET, Resonic.id("y1"));

    @Inject(method = "fromSettings", at = @At("HEAD"), cancellable = true)
    private static void resonic$fromSettings(WorldDimensions dimensions, CallbackInfoReturnable<Optional<ResourceKey<WorldPreset>>> cir) {
        if (dimensions.get(LevelStem.OVERWORLD).map(stem -> stem.generator() instanceof ResonicChunkGenerator).orElse(false)) {
            cir.setReturnValue(Optional.of(RESONIC));
        }
    }
}
