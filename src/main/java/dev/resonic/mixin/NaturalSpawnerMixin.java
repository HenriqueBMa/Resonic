package dev.resonic.mixin;

import dev.resonic.world.RiverSpawns;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Salmon and squid in every Resonic river and lake, also where the water has
 * a land biome (see RiverSpawns.withRiverMobs). mobsAt is where natural
 * spawning gets its list both to pick a mob and to re-check it, so one hook
 * keeps the two consistent.
 */
@Mixin(NaturalSpawner.class)
abstract class NaturalSpawnerMixin {
    @Inject(method = "mobsAt", at = @At("RETURN"), cancellable = true)
    private static void resonic$riverMobs(ServerLevel level, StructureManager structureManager, ChunkGenerator generator,
                                          MobCategory category, BlockPos pos, Holder<Biome> biome,
                                          CallbackInfoReturnable<WeightedList<MobSpawnSettings.SpawnerData>> cir) {
        WeightedList<MobSpawnSettings.SpawnerData> list = cir.getReturnValue();
        WeightedList<MobSpawnSettings.SpawnerData> more = RiverSpawns.withRiverMobs(level, category, pos, biome, list);
        if (more != list) cir.setReturnValue(more);
    }
}
