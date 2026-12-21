package dev.resonic.world;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Boats up river steps, from the server alone (the user, 2026-11-22: "is it
 * possible to make boats go upstream (1-2 block differences only) without
 * making it a client side mod as well?"). The client moves a boat its player
 * steers, so the server cannot make it glide; it can move it and tell the
 * client (ClientboundMoveVehiclePacket, as it corrects a vehicle) and set
 * its motion (a motion packet, which the client takes for the vehicle it
 * rides too).
 *
 * A Resonic river step is rarely a wall: below it, a thin layer of flowing
 * water runs down on top of the lower pool for several blocks, a ramp from
 * the lower water's surface up to the upper one. So it works like an
 * escalator: every STEP_TICKS ticks, for every player steering a boat on a
 * Resonic world and holding forward, the water surface LOOK_AHEAD blocks
 * ahead (block plus its fluid height: a flowing block is shallower) is
 * compared with the surface under the boat; if it stands RISE_MIN to
 * MAX_RISE higher, the boat is moved STEP_FORWARD on and up by exactly that
 * difference (so it rides the same depth on the higher water), and its
 * motion is reset to a push along its heading (LAND_PUSH) so the current
 * does not carry it back. Taller falls are left alone.
 *
 * Before (round 56): one lift of a whole block, a block on, when the top
 * water block ahead was a block higher: that was the ramp's thin flowing
 * layer, not the upper water; the boat was set a block up over water a
 * fraction of a block deep, sank to the pool below and the current took it
 * back down (the user: "I climb the first degree of water, than I'm dragged
 * down"). Then a landing on still water past the lip: the upper water is
 * often 5-8 blocks on, past the ramp, and nothing lifted.
 */
public final class BoatLift {
    private BoatLift() {}

    public static final int MAX_RISE = 2;
    static final int STEP_TICKS = 2;
    // RISE_MIN 0.12 at first: a ramp's flowing layer deepens by 1/9 of a block
    // per block (0.11), and every climb stalled on it short of the upper water.
    static final double LOOK_AHEAD = 1.2, STEP_FORWARD = 0.5, RISE_MIN = 0.05, LAND_PUSH = 0.12;
    private static final Map<UUID, Long> lastStep = new HashMap<>();

    /** Every server tick of every level (ServerTickEvents.END_WORLD_TICK). */
    public static void tick(ServerLevel level) {
        if (!(level.getChunkSource().getGenerator() instanceof ResonicChunkGenerator)) return;
        long now = level.getGameTime();
        if ((now & 1023) == 0) lastStep.values().removeIf(t -> now - t > 200);   // forget old boats now and then
        for (ServerPlayer p : level.players()) {
            if (!(p.getVehicle() instanceof AbstractBoat boat) || boat.getControllingPassenger() != p) continue;
            if (!p.getLastClientInput().forward()) continue;
            Long t = lastStep.get(boat.getUUID());
            if (t != null && now - t < STEP_TICKS) continue;
            Vec3 to = stepTarget(level, boat);
            if (to == null) continue;
            boat.absSnapTo(to.x, to.y, to.z, boat.getYRot(), boat.getXRot());
            double yaw = Math.toRadians(boat.getYRot());
            boat.setDeltaMovement(-Math.sin(yaw) * LAND_PUSH, 0, Math.cos(yaw) * LAND_PUSH);
            p.connection.send(ClientboundMoveVehiclePacket.fromEntity(boat));
            p.connection.send(new ClientboundSetEntityMotionPacket(boat));
            lastStep.put(boat.getUUID(), now);
        }
    }

    /**
     * One step up for boat, or null: the water surface (surfaceAt) LOOK_AHEAD
     * blocks ahead along its heading stands RISE_MIN to MAX_RISE above the
     * surface under it; it moves STEP_FORWARD on and up by that difference,
     * if its box is free there.
     */
    public static Vec3 stepTarget(ServerLevel level, AbstractBoat boat) {
        double x = boat.getX(), y = boat.getY(), z = boat.getZ();
        double own = surfaceAt(level, x, z, Mth.floor(y) + 1, 3);
        if (Double.isNaN(own)) return null;
        double yaw = Math.toRadians(boat.getYRot()), fx = -Math.sin(yaw), fz = Math.cos(yaw);
        double ahead = surfaceAt(level, x + fx * LOOK_AHEAD, z + fz * LOOK_AHEAD, Mth.floor(own) + MAX_RISE, MAX_RISE + 1);
        if (Double.isNaN(ahead)) return null;
        double rise = ahead - own;
        if (rise < RISE_MIN || rise > MAX_RISE + 0.05) return null;
        double nx = x + fx * STEP_FORWARD, nz = z + fz * STEP_FORWARD;
        AABB box = boat.getBoundingBox().move(nx - x, rise, nz - z);
        if (!level.noCollision(boat, box)) return null;
        return new Vec3(nx, y + rise, nz);
    }

    /**
     * Water surface height (blocks) over column (x, z): its highest water
     * block with no water above, searching from y0 down `depth` blocks, plus
     * that block's fluid height (8/9 for still water, less for shallow
     * flowing water); NaN if none.
     */
    public static double surfaceAt(ServerLevel level, double x, double z, int y0, int depth) {
        int bx = Mth.floor(x), bz = Mth.floor(z);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int y = y0; y > y0 - depth - 1; y--) {
            FluidState fs = level.getFluidState(pos.set(bx, y, bz));
            if (!fs.is(FluidTags.WATER)) continue;
            if (level.getFluidState(pos.set(bx, y + 1, bz)).is(FluidTags.WATER)) continue;
            return y + fs.getHeight(level, pos.set(bx, y, bz));
        }
        return Double.NaN;
    }
}
