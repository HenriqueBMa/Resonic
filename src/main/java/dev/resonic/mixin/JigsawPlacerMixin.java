package dev.resonic.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import core.terrain.WorldModel;
import dev.resonic.world.ResonicChunkGenerator;
import dev.resonic.world.VillageJigsaw;
import java.util.List;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.RandomSource;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.util.SequencedPriorityIterator;
import net.minecraft.world.level.levelgen.structure.pools.EmptyPoolElement;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.pools.alias.PoolAliasLookup;
import net.minecraft.world.level.levelgen.structure.templatesystem.LiquidSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Villages in Resonic worlds laid out round rivers (VillageJigsaw). One Placer
 * lays out one village.
 *  - Every piece vanilla would keep (its box fits: Shapes.joinIsNotEmpty is
 *    false) is also asked VillageJigsaw.allowed; refused, it counts as not
 *    fitting and vanilla tries its next piece, turn or joint.
 *  - After a piece's connectors are tried (end of tryPlacingChildren), a
 *    street that reached a river may get a bridge and a street past it
 *    (VillageJigsaw.tryBridges); the village grows on from that street.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.structure.pools.JigsawPlacement$Placer")
abstract class JigsawPlacerMixin {
    @Shadow @Final private List<? super PoolElementStructurePiece> pieces;
    @Shadow @Final private StructureTemplateManager structureTemplateManager;
    @Shadow @Final private int maxDepth;

    @Shadow abstract void tryPlacingChildren(PoolElementStructurePiece piece, MutableObject<VoxelShape> free, int depth, boolean expansionHack,
                                             LevelHeightAccessor height, RandomState randomState, PoolAliasLookup aliases, LiquidSettings liquid);

    /** The step a street past a bridge counts as (the first piece is step 0). */
    @Unique private static final int FAR_SIDE_DEPTH = 1;

    @Unique private VillageJigsaw.Village resonic$village;
    @Unique private boolean resonic$notVillage;

    @Unique
    private VillageJigsaw.Village resonic$village(RandomState randomState, String poolPath) {
        if (resonic$village != null || resonic$notVillage) return resonic$village;
        WorldModel model = ResonicChunkGenerator.modelOf(randomState);
        if (model == null || !model.settings.villageBridges || !poolPath.startsWith("village/") || pieces.isEmpty()
            || !(pieces.get(0) instanceof PoolElementStructurePiece first)) {
            resonic$notVillage = true;
            return null;
        }
        resonic$village = VillageJigsaw.start(model, first, structureTemplateManager);
        return resonic$village;
    }

    @WrapOperation(method = "tryPlacingChildren", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/phys/shapes/Shapes;joinIsNotEmpty(Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/phys/shapes/BooleanOp;)Z"))
    private boolean resonic$villageFits(VoxelShape free, VoxelShape box, BooleanOp op, Operation<Boolean> original,
                                       @Local(argsOnly = true) RandomState randomState,
                                       @Local(ordinal = 0) ResourceKey<StructureTemplatePool> pool,
                                       @Local(ordinal = 1) StructurePoolElement candidate,
                                       @Local(ordinal = 3) BoundingBox placedBox,
                                       @Local(argsOnly = true) PoolElementStructurePiece parent) {
        VillageJigsaw.Village v = resonic$village(randomState, pool.identifier().getPath());
        boolean outside = original.call(free, box, op);
        if (outside) {                                                         // vanilla: does not fit
            if (v != null) VillageJigsaw.noFit(v, placedBox, candidate.getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING);
            return true;
        }
        if (v == null) return false;
        boolean street = candidate.getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING;
        // Same land at another height (VillageJigsaw, "Pieces on the same land"):
        // refused within STACK_GAP blocks, unless a building may take the streets' land.
        VillageJigsaw.Overlap ov = VillageJigsaw.overlapCheck(v, placedBox, street, pieces, parent);
        if (ov.refuse() != null) {
            VillageJigsaw.refusedStacked(v, placedBox, street, ov.refuse());
            return true;
        }
        if (!VillageJigsaw.allowed(v, placedBox, street, candidate.toString())) return true;
        VillageJigsaw.takeOut(v, ov, pieces);
        return false;
    }

    /**
     * A village piece's house slots are tried before its other connectors
     * (vanilla shuffles them all): the land beside a street goes to its
     * houses before its onward streets claim it (the user, 2026-11-27,
     * "prioritize putting houses on empty slots"; a taiga village had 104
     * streets and 7 buildings, most house tries finding a street in the way).
     * Each group keeps vanilla's shuffled order.
     */
    @WrapOperation(method = "tryPlacingChildren", at = @At(value = "INVOKE", ordinal = 0,
        target = "Lnet/minecraft/world/level/levelgen/structure/pools/StructurePoolElement;getShuffledJigsawBlocks(Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Rotation;Lnet/minecraft/util/RandomSource;)Ljava/util/List;"))
    private List<StructureTemplate.JigsawBlockInfo> resonic$housesFirst(StructurePoolElement element, StructureTemplateManager templates, BlockPos pos,
                                                                       Rotation rotation, RandomSource random, Operation<List<StructureTemplate.JigsawBlockInfo>> original,
                                                                       @Local(argsOnly = true) PoolElementStructurePiece piece) {
        List<StructureTemplate.JigsawBlockInfo> l = original.call(element, templates, pos, rotation, random);
        if (resonic$village == null) return l;
        // Only what this call may grow (VillageJigsaw.Queued: each street way out its own turn).
        VillageJigsaw.Allow allow = resonic$village.allow.get(piece);
        List<StructureTemplate.JigsawBlockInfo> out = new java.util.ArrayList<>(l.size());
        for (StructureTemplate.JigsawBlockInfo j : l) if (j.pool().identifier().getPath().contains("/houses") && (allow == null || allow.lets(j))) out.add(j);
        for (StructureTemplate.JigsawBlockInfo j : l) if (!j.pool().identifier().getPath().contains("/houses") && (allow == null || allow.lets(j))) out.add(j);
        return out;
    }

    /**
     * House slots are filled when anything fits: vanilla's house pools hold
     * an empty element, and a slot whose shuffle reaches it is left bare (the
     * user, 2026-11-27, of a taiga village: "very few building and it has
     * many useless streets, prioritize putting houses on empty slots"). The
     * empty element is taken out of a village's house pools here (the main
     * pool only; ordinal 0), so every house in the pool is tried first.
     */
    @WrapOperation(method = "tryPlacingChildren", at = @At(value = "INVOKE", ordinal = 0,
        target = "Lnet/minecraft/world/level/levelgen/structure/pools/StructureTemplatePool;getShuffledTemplates(Lnet/minecraft/util/RandomSource;)Ljava/util/List;"))
    private List<StructurePoolElement> resonic$noEmptyHouseSlots(StructureTemplatePool pool, RandomSource random, Operation<List<StructurePoolElement>> original,
                                                               @Local(ordinal = 0) ResourceKey<StructureTemplatePool> key,
                                                               @Local(argsOnly = true) PoolElementStructurePiece piece) {
        List<StructurePoolElement> l = original.call(pool, random);
        if (resonic$village == null || !key.identifier().getPath().contains("/houses")) return l;
        List<StructurePoolElement> out = new java.util.ArrayList<>(l);
        out.removeIf(e -> e == EmptyPoolElement.INSTANCE);
        // Farms by distance from the centre, fewer libraries, homes and workplaces by turns.
        return VillageJigsaw.houseOrder(resonic$village, out, random, piece);
    }

    /**
     * Growth order (VillageJigsaw, "Growth order"): a new piece waits in
     * vanilla's queue at the priority its cost gives (cheapest grows first)
     * instead of vanilla's one priority for all village pieces.
     */
    @WrapOperation(method = "tryPlacingChildren", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/util/SequencedPriorityIterator;add(Ljava/lang/Object;I)V"))
    private void resonic$queue(SequencedPriorityIterator<Object> queue, Object state, int priority, Operation<Void> original,
                               @Local(argsOnly = true) int depth,
                               @Local(ordinal = 1) PoolElementStructurePiece child) {
        VillageJigsaw.Village v = resonic$village;
        original.call(queue, state, v == null ? priority : VillageJigsaw.queue(v, child, state, depth + 1));
    }

    /** A queued piece's turn: grow it, or drop it (the village reached its stop cost, or steep ground and the village big enough). */
    @Inject(method = "tryPlacingChildren", at = @At("HEAD"), cancellable = true)
    private void resonic$turn(PoolElementStructurePiece piece, MutableObject<VoxelShape> free, int depth, boolean expansionHack,
                              LevelHeightAccessor height, RandomState randomState, PoolAliasLookup aliases, LiquidSettings liquid,
                              CallbackInfo ci) {
        // (Village pieces' space was taken by footprint at every height for a
        // while, so streets on hills could not run over a lower plaza or lot;
        // the user had it put back to vanilla's 3D test, 2026-11-27.)
        // The first piece waits in line like any other, its ways out one at a time.
        if (depth == 0 && resonic$village == null && !resonic$notVillage && !pieces.isEmpty() && pieces.get(0) == piece
            && piece.getElement().toString().contains("village/")) {
            VillageJigsaw.Village fv = resonic$village(randomState, "village/");
            if (fv != null) VillageJigsaw.queueFirst(fv, piece);
        }
        VillageJigsaw.Village v = resonic$village;
        if (v == null) return;
        // Vanilla's free space for the village's pieces: the first piece's (pieces
        // laid outside their parent take from it, as nearly all village pieces are).
        if (resonic$rootFree == null && !pieces.isEmpty() && pieces.get(0) == piece) resonic$rootFree = free;
        // Dead-end streets of no use for the last DEAD_FOR pieces come out
        // (VillageJigsaw, "Dead-end pruning"), before this piece grows (it may be one).
        if (VillageJigsaw.pruneNow(v)) {
            List<BoundingBox> gone = VillageJigsaw.prune(v, pieces);
            if (!gone.isEmpty() && resonic$rootFree != null) resonic$giveBack(v, gone);
        }
        VillageJigsaw.Turn t = VillageJigsaw.turn(v, piece, pieces.size());
        VillageJigsaw.Queued back = v.requeue;
        if (back != null) {                                                    // its other ways out go back in line
            if (back.state() == null) back.state(VillageJigsaw.startState(v, piece, free));
            if (back.state() != null) ((SequencedPriorityIterator<Object>) (SequencedPriorityIterator<?>) placing).add(back.state(), back.priority());
            else resonic$firstLater = true;                                    // no entry class known yet: put back at the end of this call
        }
        switch (t) {
            case GROW -> { }
            case SKIP -> ci.cancel();
            case DROP -> {
                // Not grown, but capped: laid out at the last depth, where vanilla
                // tries only each connector's fallback pool (a street's end caps,
                // nothing for houses), so a street ends tidily instead of open.
                ci.cancel();
                v.capping = true;
                try {
                    tryPlacingChildren(piece, free, maxDepth, expansionHack, height, randomState, aliases, liquid);
                } finally {
                    v.capping = false;
                    v.allow.remove(piece);
                }
            }
        }
    }

    @Shadow @Final SequencedPriorityIterator<?> placing;

    /** The first piece's free space (see resonic$turn). */
    @Unique private MutableObject<VoxelShape> resonic$rootFree;

    /**
     * Pruned pieces' space goes back into the free space, so later pieces (a
     * building above all) may use the land; what other pieces or bridges still
     * hold there stays taken. Rejected: leaving it taken (the land a pruned
     * street held would be lost to the village, as before).
     */
    @Unique
    private void resonic$giveBack(VillageJigsaw.Village v, List<BoundingBox> gone) {
        VoxelShape s = resonic$rootFree.getValue();
        for (BoundingBox b : gone) s = Shapes.joinUnoptimized(s, Shapes.create(AABB.of(b)), BooleanOp.OR);
        for (BoundingBox b : gone) {
            for (Object o : pieces) {
                BoundingBox pb = ((PoolElementStructurePiece) o).getBoundingBox();
                if (pb.intersects(b)) s = Shapes.joinUnoptimized(s, Shapes.create(AABB.of(pb)), BooleanOp.ONLY_FIRST);
            }
            for (BoundingBox bb : VillageJigsaw.bridgeBoxes(v))
                if (bb.intersects(b)) s = Shapes.joinUnoptimized(s, Shapes.create(AABB.of(bb)), BooleanOp.ONLY_FIRST);
        }
        resonic$rootFree.setValue(s.optimize());
    }

    /** The first piece has ways out left but vanilla's entry class was not known yet when its turn came. */
    @Unique private boolean resonic$firstLater;

    @Inject(method = "tryPlacingChildren", at = @At("TAIL"))
    private void resonic$bridges(PoolElementStructurePiece piece, MutableObject<VoxelShape> free, int depth, boolean expansionHack,
                                 LevelHeightAccessor height, RandomState randomState, PoolAliasLookup aliases, LiquidSettings liquid,
                                 CallbackInfo ci) {
        VillageJigsaw.Village v = resonic$village;
        if (v == null) return;
        if (v.capping) return;                                                 // a dropped spot: end caps only, no bridge
        VillageJigsaw.turnOver(v, piece);                                      // a street on pruned land is judged next turn
        var crossings = VillageJigsaw.tryBridges(v, piece, structureTemplateManager, liquid,
            b -> !Shapes.joinIsNotEmpty(free.getValue(), Shapes.create(AABB.of(b).deflate(0.25)), BooleanOp.ONLY_SECOND));
        for (VillageJigsaw.Crossing c : crossings) {
            // Their space is taken, as vanilla takes a placed piece's.
            List<Object> all = (List<Object>) (List<?>) pieces;
            for (PoolElementStructurePiece a : c.approach()) {
                free.setValue(Shapes.joinUnoptimized(free.getValue(), Shapes.create(AABB.of(a.getBoundingBox())), BooleanOp.ONLY_FIRST));
                all.add(a);
            }
            free.setValue(Shapes.joinUnoptimized(free.getValue(), Shapes.create(AABB.of(c.bridge().getBoundingBox())), BooleanOp.ONLY_FIRST));
            // The bridge goes to the finished village later (StructureMixin):
            // vanilla's list is of jigsaw pieces only and casts each one
            // (ClassCastException with the bridge in it).
            VillageJigsaw.pendingBridges().add(c.bridge());
            v.keep.add(piece);                                                 // a bridge's two streets stay (dead-end pruning)
            if (c.far() == null) continue;                                     // it joins a street already there
            free.setValue(Shapes.joinUnoptimized(free.getValue(), Shapes.create(AABB.of(c.far().getBoundingBox())), BooleanOp.ONLY_FIRST));
            all.add(c.far());
            v.keep.add(c.far());
            // The village grows on from the far street, as from any new piece,
            // but with the steps counted afresh (FAR_SIDE_DEPTH): the new side
            // gets the whole depth limit. Counted on from the bridge's street, a
            // bridge laid 9 steps out left its far side at the last step, where
            // vanilla lays only end caps (the user, 2026-11-27: "crossed the
            // river once and then got terminated without visiting the other side
            // well enough"). The village's reach (90 blocks), its bridges (2-3)
            // and the stop at cost 100 still bound it.
            tryPlacingChildren(c.far(), free, FAR_SIDE_DEPTH, expansionHack, height, randomState, aliases, liquid);
        }
        v.allow.remove(piece);
        // The first piece's other ways out back in line, now that vanilla has
        // queued something (its entry class is known); if nothing was queued,
        // its next way out grows straight away.
        if (resonic$firstLater && !pieces.isEmpty() && pieces.get(0) == piece) {
            resonic$firstLater = false;
            VillageJigsaw.Queued q = v.queued.get(piece);
            if (q != null) {
                q.state(VillageJigsaw.startState(v, piece, free));
                if (q.state() != null) ((SequencedPriorityIterator<Object>) (SequencedPriorityIterator<?>) placing).add(q.state(), q.priority());
                else tryPlacingChildren(piece, free, depth, expansionHack, height, randomState, aliases, liquid);
            }
        }
    }
}
