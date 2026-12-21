package dev.resonic.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import core.terrain.WorldModel;
import dev.resonic.world.ResonicChunkGenerator;
import dev.resonic.world.VillageJigsaw;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.pools.JigsawPlacement;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.templatesystem.LiquidSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.List;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;

/**
 * A village's first piece (its town centre) is placed clear of water and
 * turned to face dry land (VillageJigsaw.startPlace). Vanilla places it as it
 * comes and turns it at random, and no other village rule sees it: a plains
 * well stood over a river, and a taiga meeting point beside one, with its only
 * street facing the water, grew nothing (the user, 2026-11-27: "make it be
 * smarter, if it fails a check somewhere, it tries somewhere else").
 *
 * The piece's construction in addPieces is wrapped: everything vanilla does
 * after it (height, the village's middle, its space) reads the piece's own
 * box, so a moved or turned piece carries the whole village with it.
 * Vanilla's random draws are unchanged.
 * Rejected: changing the turn and place as two separate local variables
 * (two injectors at one point, each seeing whether the other ran first).
 */
@Mixin(JigsawPlacement.class)
abstract class JigsawPlacementMixin {
    private static final String ADD_PIECES = "addPieces(Lnet/minecraft/world/level/levelgen/structure/Structure$GenerationContext;Lnet/minecraft/core/Holder;Ljava/util/Optional;ILnet/minecraft/core/BlockPos;ZLjava/util/Optional;Lnet/minecraft/world/level/levelgen/structure/structures/JigsawStructure$MaxDistance;Lnet/minecraft/world/level/levelgen/structure/pools/alias/PoolAliasLookup;Lnet/minecraft/world/level/levelgen/structure/pools/DimensionPadding;Lnet/minecraft/world/level/levelgen/structure/templatesystem/LiquidSettings;)Ljava/util/Optional;";

    /**
     * Bigger villages (WorldSettings.bigVillages; the user, 2026-11-27:
     * "allow the distance to be 90 blocks from center / allow depth to be 10
     * steps"): vanilla's village structures say 6 steps and 80 blocks. Changed
     * here, as the layout starts, rather than by replacing the five village
     * structure files in a data pack: those would change villages in every
     * world, old Resonic worlds and vanilla ones too.
     */
    // BIG_DEPTH was 10; the user, 2026-11-27: "let villages go up to 15 steps away from the center".
    private static final int BIG_DEPTH = 15, BIG_REACH = 90;

    private static boolean bigVillage(Structure.GenerationContext context, Holder<StructureTemplatePool> pool) {
        WorldModel model = ResonicChunkGenerator.modelOf(context.randomState());
        return model != null && model.settings.bigVillages
            && pool.unwrapKey().map(k -> k.identifier().getPath().startsWith("village/")).orElse(false);
    }

    /** The layout is done: a village's dead-end streets come out (VillageJigsaw.finish). */
    @Inject(method = "addPieces(Lnet/minecraft/world/level/levelgen/RandomState;IZLnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;Lnet/minecraft/world/level/LevelHeightAccessor;Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/Registry;Lnet/minecraft/world/level/levelgen/structure/PoolElementStructurePiece;Ljava/util/List;Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/level/levelgen/structure/pools/alias/PoolAliasLookup;Lnet/minecraft/world/level/levelgen/structure/templatesystem/LiquidSettings;)V",
        at = @At("TAIL"))
    private static void resonic$pruneVillage(CallbackInfo ci, @Local(argsOnly = true) List<PoolElementStructurePiece> pieces) {
        VillageJigsaw.finish(pieces);
    }

    @ModifyVariable(method = ADD_PIECES, at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private static int resonic$villageDepth(int depth, @Local(argsOnly = true) Structure.GenerationContext context,
                                            @Local(argsOnly = true) Holder<StructureTemplatePool> pool) {
        return bigVillage(context, pool) ? Math.max(depth, BIG_DEPTH) : depth;
    }

    @ModifyVariable(method = ADD_PIECES, at = @At("HEAD"), argsOnly = true)
    private static JigsawStructure.MaxDistance resonic$villageReach(JigsawStructure.MaxDistance reach,
                                                                    @Local(argsOnly = true) Structure.GenerationContext context,
                                                                    @Local(argsOnly = true) Holder<StructureTemplatePool> pool) {
        return bigVillage(context, pool) && reach.horizontal() < BIG_REACH ? new JigsawStructure.MaxDistance(BIG_REACH, reach.vertical()) : reach;
    }

    @WrapOperation(
        method = "addPieces(Lnet/minecraft/world/level/levelgen/structure/Structure$GenerationContext;Lnet/minecraft/core/Holder;Ljava/util/Optional;ILnet/minecraft/core/BlockPos;ZLjava/util/Optional;Lnet/minecraft/world/level/levelgen/structure/structures/JigsawStructure$MaxDistance;Lnet/minecraft/world/level/levelgen/structure/pools/alias/PoolAliasLookup;Lnet/minecraft/world/level/levelgen/structure/pools/DimensionPadding;Lnet/minecraft/world/level/levelgen/structure/templatesystem/LiquidSettings;)Ljava/util/Optional;",
        at = @At(value = "NEW", target = "net/minecraft/world/level/levelgen/structure/PoolElementStructurePiece"))
    private static PoolElementStructurePiece resonic$placeStart(StructureTemplateManager templates, StructurePoolElement element, BlockPos pos,
                                                                int groundDelta, Rotation rotation, BoundingBox box, LiquidSettings liquid,
                                                                Operation<PoolElementStructurePiece> original,
                                                                @Local(argsOnly = true) Structure.GenerationContext context,
                                                                @Local(argsOnly = true) Holder<StructureTemplatePool> pool) {
        WorldModel model = ResonicChunkGenerator.modelOf(context.randomState());
        boolean village = model != null && model.settings.villageBridges
            && pool.unwrapKey().map(k -> k.identifier().getPath().startsWith("village/")).orElse(false);
        if (village) {
            WorldModel m = model;
            VillageJigsaw.StartPlace s = VillageJigsaw.startPlace(model, element, templates, pos, rotation, c -> {
                int y = (int) m.naturalGroundY(c.getX(), c.getZ());
                return context.validBiome().test(context.biomeSource().getNoiseBiome(QuartPos.fromBlock(c.getX()), QuartPos.fromBlock(y),
                    QuartPos.fromBlock(c.getZ()), context.randomState().sampler()));
            });
            if (s != null) {
                pos = s.pos();
                rotation = s.rotation();
                box = element.getBoundingBox(templates, pos, rotation);
            }
        }
        return original.call(templates, element, pos, groundDelta, rotation, box, liquid);
    }
}
