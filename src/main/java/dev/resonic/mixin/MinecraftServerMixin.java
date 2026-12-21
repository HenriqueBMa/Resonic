package dev.resonic.mixin;

import core.rivers.ColumnPatch;
import core.terrain.WorldModel;
import dev.resonic.world.ResonicChunkGenerator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.MiscOverworldFeatures;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.progress.LevelLoadListener;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.ServerLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A new Resonic world gets its spawn at x 0, z 0 (the user, 2026-11-19), on
 * top of the ground or water there, or the nearest spot to it off glaciers and
 * stone cliffs (fit; the user, 2026-12-13).
 *
 * Vanilla's setInitialSpawn searches the climate within 2048 blocks for a
 * spot it likes (inland, off the valley slice), then loads up to 11 x 11
 * chunks there looking for a solid top block. Here none of that runs: the
 * height comes from the world model (WorldModel.chunk, no Minecraft chunk is
 * generated), so creating the world no longer waits on that search (seed
 * 4889353258570210537 never got past "Selecting global world spawn"; why is
 * still unknown). The bonus chest, if asked for, is placed there as vanilla
 * does, and the loading screen gets the same start / focus / finish calls.
 *
 * Players joining for the first time are still spread over the
 * spawnRadius game rule (default 10 blocks) around it, and moved up out of
 * trees and blocks, by vanilla. Debug worlds and non-Resonic worlds keep
 * vanilla's behaviour.
 */
@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin {
    @Inject(method = "setInitialSpawn", at = @At("HEAD"), cancellable = true)
    private static void resonic$spawnAtOrigin(ServerLevel level, ServerLevelData data, boolean bonusChest, boolean debug,
                                              LevelLoadListener listener, CallbackInfo ci) {
        if (debug) return;
        WorldModel model = ResonicChunkGenerator.modelOf(level.getChunkSource().randomState());
        if (model == null) return;
        listener.start(LevelLoadListener.Stage.PREPARE_GLOBAL_SPAWN, 0);
        listener.updateFocus(level.dimension(), new ChunkPos(0, 0));
        // The nearest spot to 0 0 off glaciers and stone cliffs (fit), 0 0 itself if there is none.
        int sx = 0, sz = 0;
        search:
        for (int r = 0; r <= SEARCH_R; r += SEARCH_STEP)
            for (int dz = -r; dz <= r; dz += SEARCH_STEP)
                for (int dx = -r; dx <= r; dx += SEARCH_STEP) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;     // this ring only
                    if (fit(model, dx, dz)) { sx = dx; sz = dz; break search; }
                }
        ColumnPatch p = model.chunk(sx >> 4, sz >> 4);
        int i = ((sz & 15) << 4) | (sx & 15);
        // Stand on the ground, or on river or lake water; below sea level (open sea) on the sea surface.
        int top = p.groundY[i];
        if (p.hasWater(i)) top = Math.max(top, p.waterY[i]);
        top = Math.max(top, level.getSeaLevel() - 1);
        BlockPos pos = new BlockPos(sx, top + 1, sz);
        data.setSpawn(LevelData.RespawnData.of(level.dimension(), pos, 0.0F, 0.0F));
        dev.resonic.Resonic.LOGGER.info("Resonic: world spawn at {} {} {}", pos.getX(), pos.getY(), pos.getZ());
        if (bonusChest) {
            level.registryAccess().lookup(Registries.CONFIGURED_FEATURE)
                .flatMap(r -> r.get(MiscOverworldFeatures.BONUS_CHEST))
                .ifPresent(f -> f.value().place(level, level.getChunkSource().getGenerator(), level.random, pos));
        }
        listener.finish(LevelLoadListener.Stage.PREPARE_GLOBAL_SPAWN);
        ci.cancel();
    }

    /** How far from 0 0 the spawn is looked for, in steps of SEARCH_STEP blocks. */
    private static final int SEARCH_R = 1024, SEARCH_STEP = 8;
    /** Around the spot (where players are spread, spawnRadius 10): FIT_R blocks each way, the ground climbing under FIT_SLOPE blocks a block. */
    private static final int FIT_R = 10;
    private static final double FIT_SLOPE = 0.8;

    /**
     * Whether players can start around (x, z) (the user, 2026-12-13: "dont spawn the player
     * in glaciers or stone cliffs"): no glacier ice, and no ground steep enough for bare
     * stone (about 40 degrees), on a 5 x 5 grid out to FIT_R blocks each way.
     */
    private static boolean fit(WorldModel model, int x, int z) {
        for (int dz = -FIT_R; dz <= FIT_R; dz += FIT_R / 2)
            for (int dx = -FIT_R; dx <= FIT_R; dx += FIT_R / 2) {
                int cx = x + dx, cz = z + dz;
                ColumnPatch q = model.chunk(cx >> 4, cz >> 4);
                if (q.iceTopY[((cz & 15) << 4) | (cx & 15)] != ColumnPatch.NO_ICE) return false;
                double gx = (ground(model, cx + 2, cz) - ground(model, cx - 2, cz)) / 4.0;
                double gz = (ground(model, cx, cz + 2) - ground(model, cx, cz - 2)) / 4.0;
                if (Math.max(Math.abs(gx), Math.abs(gz)) >= FIT_SLOPE) return false;
            }
        return true;
    }

    private static int ground(WorldModel model, int x, int z) {
        return model.chunk(x >> 4, z >> 4).groundY[((z & 15) << 4) | (x & 15)];
    }
}
