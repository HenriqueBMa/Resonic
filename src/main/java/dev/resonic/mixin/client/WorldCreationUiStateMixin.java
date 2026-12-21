package dev.resonic.mixin.client;

import dev.resonic.Resonic;
import dev.resonic.client.ResonicCustomizeScreen;
import net.minecraft.client.gui.screens.worldselection.PresetEditor;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Gives the Resonic world types a "Customize" button. Vanilla looks the editor
 * up in PresetEditor.EDITORS, an immutable map with no registration hook, so
 * the lookup itself is patched.
 */
@Mixin(WorldCreationUiState.class)
abstract class WorldCreationUiStateMixin {
    /** Customize settings of the world on the screen before the world type is set, if it is a Resonic world. */
    @org.spongepowered.asm.mixin.Unique
    private dev.resonic.world.ResonicCustom resonic$kept;

    /**
     * Setting the world type replaces the dimensions with the type's defaults.
     * When the screen already holds a Resonic world with Customize settings
     * (Re-Create copies the old world's) and the type set is Resonic, those
     * settings are put back (the user, 2026-11-19: Re-Create keeps all the
     * Customize options). Choosing Resonic after another type starts fresh.
     */
    @Inject(method = "setWorldType", at = @At("HEAD"))
    private void resonic$keepCustom(WorldCreationUiState.WorldTypeEntry entry, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        var g = ((WorldCreationUiState) (Object) this).getSettings().selectedDimensions().overworld();
        resonic$kept = g instanceof dev.resonic.world.ResonicChunkGenerator r ? r.custom().orElse(null) : null;
    }

    @Inject(method = "setWorldType", at = @At("RETURN"))
    private void resonic$restoreCustom(WorldCreationUiState.WorldTypeEntry entry, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Holder<WorldPreset> preset = entry.preset();
        boolean resonic = preset != null && preset.unwrapKey().map(k -> k.identifier().getNamespace().equals(Resonic.MOD_ID)).orElse(false);
        if (resonic && resonic$kept != null) ResonicCustomizeScreen.apply((WorldCreationUiState) (Object) this, resonic$kept);
        resonic$kept = null;
    }
    @Inject(method = "getPresetEditor", at = @At("HEAD"), cancellable = true)
    private void resonic$presetEditor(CallbackInfoReturnable<PresetEditor> cir) {
        Holder<WorldPreset> preset = ((WorldCreationUiState) (Object) this).getWorldType().preset();
        if (preset != null && preset.unwrapKey().map(k -> k.identifier().getNamespace().equals(Resonic.MOD_ID)).orElse(false)) {
            cir.setReturnValue(ResonicCustomizeScreen::new);
        }
    }
}
