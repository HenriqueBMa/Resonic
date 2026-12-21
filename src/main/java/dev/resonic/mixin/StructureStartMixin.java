package dev.resonic.mixin;

import dev.resonic.world.VillageBridges;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * After a structure's pieces are placed in a chunk, villages get their
 * streets out of rivers and bridges over them (VillageBridges), before the
 * chunk's trees and flowers. Does nothing outside Resonic worlds.
 */
@Mixin(StructureStart.class)
abstract class StructureStartMixin {
    /** Before the pieces: hillside ground out of village buildings (VillageBridges.beforePlace). */
    @Inject(method = "placeInChunk", at = @At("HEAD"))
    private void resonic$villageInteriors(WorldGenLevel level, StructureManager structures, ChunkGenerator generator, RandomSource random,
                                          BoundingBox chunkBox, ChunkPos chunkPos, CallbackInfo ci) {
        VillageBridges.beforePlace((StructureStart) (Object) this, level, chunkBox);
    }

    @Inject(method = "placeInChunk", at = @At("TAIL"))
    private void resonic$villageBridges(WorldGenLevel level, StructureManager structures, ChunkGenerator generator, RandomSource random,
                                        BoundingBox chunkBox, ChunkPos chunkPos, CallbackInfo ci) {
        VillageBridges.afterPlace((StructureStart) (Object) this, level, chunkBox);
    }
}
