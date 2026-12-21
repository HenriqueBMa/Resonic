package dev.resonic.mixin;

import dev.resonic.world.StructureMover;
import java.util.function.Predicate;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Structures built in a river are built again beside it (StructureMover).
 * Hooks the one place vanilla builds a structure start for a chunk
 * (ChunkGenerator.tryGenerateStructure); StructureMover does nothing unless
 * the world's RandomState is Resonic's, so other dimensions and vanilla
 * worlds are untouched.
 * (Rejected: @WrapOperation would combine better with other mods hooking the
 * same call, but the project uses plain Mixin injectors elsewhere; switch if
 * a conflict ever shows up.)
 */
@Mixin(ChunkGenerator.class)
abstract class ChunkGeneratorMixin {
    @Redirect(method = "tryGenerateStructure", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/levelgen/structure/Structure;generate(Lnet/minecraft/core/Holder;Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/core/RegistryAccess;Lnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/world/level/biome/BiomeSource;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;JLnet/minecraft/world/level/ChunkPos;ILnet/minecraft/world/level/LevelHeightAccessor;Ljava/util/function/Predicate;)Lnet/minecraft/world/level/levelgen/structure/StructureStart;"))
    private StructureStart resonic$generate(Structure structure, Holder<Structure> holder, ResourceKey<Level> dimension, RegistryAccess registries,
                                            ChunkGenerator generator, BiomeSource biomes, RandomState randomState, StructureTemplateManager templates,
                                            long seed, ChunkPos chunkPos, int references, LevelHeightAccessor height, Predicate<Holder<Biome>> validBiome) {
        return StructureMover.generate(structure, holder, dimension, registries, generator, biomes, randomState, templates, seed, chunkPos, references, height, validBiome);
    }
}
