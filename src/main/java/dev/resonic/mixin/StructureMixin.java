package dev.resonic.mixin;

import dev.resonic.world.VillageJigsaw;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * A village's bridges (VillageJigsaw) join its pieces once vanilla has built
 * the structure: vanilla's jigsaw list holds only jigsaw pieces. Every
 * Structure.generate starts with no bridges pending and ends taking those its
 * layout laid. Does nothing when no bridge was laid (all structures but
 * villages with bridges, in every world).
 */
@Mixin(Structure.class)
abstract class StructureMixin {
    @Inject(method = "generate", at = @At("HEAD"))
    private void resonic$noBridgesYet(CallbackInfoReturnable<StructureStart> cir) {
        VillageJigsaw.pendingBridges().clear();
    }

    @Inject(method = "generate", at = @At("RETURN"), cancellable = true)
    private void resonic$addBridges(CallbackInfoReturnable<StructureStart> cir) {
        List<StructurePiece> bridges = VillageJigsaw.pendingBridges();
        if (bridges.isEmpty()) return;
        StructureStart s = cir.getReturnValue();
        if (s.isValid()) {
            List<StructurePiece> all = new ArrayList<>(s.getPieces());
            all.addAll(bridges);
            cir.setReturnValue(new StructureStart(s.getStructure(), s.getChunkPos(), s.getReferences(), new PiecesContainer(all)));
        }
        bridges.clear();
    }
}
