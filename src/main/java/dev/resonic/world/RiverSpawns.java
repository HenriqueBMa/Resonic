package dev.resonic.world;

import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.random.Weighted;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.Blocks;

/**
 * Fish (cod, salmon, pufferfish, tropical fish) and squid may only spawn
 * between sea level and 13 blocks below it (WaterAnimal and
 * AgeableWaterCreature spawn rules). Vanilla rivers lie at sea level; ours
 * run through valleys high above it, so nothing ever spawned in them.
 *
 * This rule is added on top (see the mixins): in a Resonic world, a spot in
 * a river or lake counts as "surface water" if it is within 13 blocks below
 * THAT water's own surface, with water above or below it (2 blocks of water;
 * many streams are shallower than vanilla's 3). Which fish appear is decided
 * by the biome, plus the river biome's water mobs anywhere in river or lake
 * water (withRiverMobs).
 */
public final class RiverSpawns {
    private RiverSpawns() {}

    /** Merged spawn lists per (land biome, category), so a spawn attempt does not build a list. */
    private static final java.util.Map<Holder<Biome>, WeightedList<MobSpawnSettings.SpawnerData>>[] MERGED = newCache();

    @SuppressWarnings("unchecked")
    private static java.util.Map<Holder<Biome>, WeightedList<MobSpawnSettings.SpawnerData>>[] newCache() {
        return new java.util.Map[] {new java.util.concurrent.ConcurrentHashMap<>(), new java.util.concurrent.ConcurrentHashMap<>()};
    }

    /**
     * The mobs that may spawn at pos in the given category, with the river
     * biome's water mobs (salmon, squid) added when pos is in a Resonic river
     * or lake whose biome is a land biome. The river biome is only given
     * from 3 blocks inside the water (see WorldModel.climate), so the edges of
     * every river, narrow streams and water high in the mountains have the
     * land biome, and most land biomes list no water mobs at all.
     * Called from NaturalSpawner.mobsAt (mixin), which both picks the mob and
     * later checks that it is still allowed there, so both see the same list.
     */
    public static WeightedList<MobSpawnSettings.SpawnerData> withRiverMobs(ServerLevel level, MobCategory category, BlockPos pos,
                                                                         Holder<Biome> biome, WeightedList<MobSpawnSettings.SpawnerData> list) {
        int slot = category == MobCategory.WATER_AMBIENT ? 0 : category == MobCategory.WATER_CREATURE ? 1 : -1;
        if (slot < 0) return list;
        WorldModel model = ResonicChunkGenerator.modelOf(level.getChunkSource().randomState());
        if (model == null) return list;
        ColumnPatch p = model.chunk(pos.getX() >> 4, pos.getZ() >> 4);
        int i = ((pos.getZ() & 15) << 4) | (pos.getX() & 15);
        if (!p.hasWater(i) || (p.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) == 0
            || pos.getY() > p.waterY[i] || pos.getY() <= p.groundY[i]) return list;
        Holder<Biome> here = biome != null ? biome : level.getBiome(pos);
        if (here.is(BiomeTags.IS_RIVER) || here.is(BiomeTags.IS_OCEAN)) return list;
        WeightedList<MobSpawnSettings.SpawnerData> cached = MERGED[slot].get(here);
        if (cached != null) return cached;
        var river = level.registryAccess().lookupOrThrow(Registries.BIOME).get(Biomes.RIVER);
        if (river.isEmpty()) return list;
        WeightedList<MobSpawnSettings.SpawnerData> add = river.get().value().getMobSettings().getMobs(category);
        WeightedList.Builder<MobSpawnSettings.SpawnerData> b = WeightedList.builder();
        for (Weighted<MobSpawnSettings.SpawnerData> w : list.unwrap()) b.add(w.value(), w.weight());
        for (Weighted<MobSpawnSettings.SpawnerData> w : add.unwrap()) if (!list.contains(w.value())) b.add(w.value(), w.weight());
        WeightedList<MobSpawnSettings.SpawnerData> merged = b.build();
        MERGED[slot].put(here, merged);
        return merged;
    }

    public static boolean surfaceWater(LevelAccessor level, BlockPos pos) {
        if (!(level instanceof ServerLevelAccessor sla)) return false;
        ServerLevel server = sla.getLevel();
        WorldModel model = ResonicChunkGenerator.modelOf(server.getChunkSource().randomState());
        if (model == null) return false;
        ColumnPatch p = model.chunk(pos.getX() >> 4, pos.getZ() >> 4);
        int i = ((pos.getZ() & 15) << 4) | (pos.getX() & 15);
        if (!p.hasWater(i) || (p.flags[i] & (ColumnPatch.RIVER | ColumnPatch.LAKE)) == 0) return false;
        int top = p.waterY[i];
        if (pos.getY() > top || pos.getY() < top - 13) return false;
        return level.getFluidState(pos).is(FluidTags.WATER)
            && (level.getBlockState(pos.above()).is(Blocks.WATER) || level.getFluidState(pos.below()).is(FluidTags.WATER));
    }
}
