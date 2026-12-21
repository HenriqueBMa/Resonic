package dev.resonic.world;

import core.rivers.ColumnPatch;
import core.rivers.RiverParams;
import core.rivers.RiverRasterizer;
import core.terrain.Region;
import core.terrain.WorldModel;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/**
 * Text for /resonic valley: the two values that shape river valleys and
 * carved lake shores (RiverRasterizer.valleyHeight) at a column, what they
 * mean there, and a small map of both around a point.
 *
 *   straightness  0.10 = nearly S-shaped valley (flat floor by the river,
 *                 steep wall, rounded top), 1 = straight cut, in between a
 *                 blend (never below 0.10);
 *   carve size    0.10-1: how far into the terrain the valley reaches
 *                 (valleyRadius times it); smaller = narrower, steeper,
 *                 down to a gorge with near-vertical walls.
 */
public final class ValleyInfo {
    private ValleyInfo() {}

    /** Lines describing the valley shape at block column (x, z). */
    public static List<Component> describe(WorldModel model, int x, int z) {
        List<Component> out = new ArrayList<>();
        Region r = model.regionAt(x + 0.5, z + 0.5);
        RiverRasterizer ras = r.rasterizer;
        RiverParams p = model.settings.rivers;
        double straight = ras.valleyStraightness(x + 0.5, z + 0.5), size = ras.valleyCarveSize(x + 0.5, z + 0.5);
        double reach = p.valleyRadius * size, slope = p.bankSlope / size;
        out.add(Component.literal("Valley shape at x " + x + ", z " + z + ":").withStyle(ChatFormatting.GOLD));
        out.add(Component.literal(String.format(java.util.Locale.ROOT, "  straightness %.2f", straight)).withStyle(ChatFormatting.WHITE)
            .append(Component.literal("  (0.10 = most S-shaped: flat floor, steep wall, rounded top; 1 = straight cut)").withStyle(ChatFormatting.GRAY)));
        out.add(Component.literal(String.format(java.util.Locale.ROOT, "  carve size %.2f", size)).withStyle(ChatFormatting.WHITE)
            .append(Component.literal(String.format(java.util.Locale.ROOT, "  (0.10-1: valleys reach %d blocks from the water; a straight cut rises %.2f per block, %d degrees)",
                Math.round(reach), slope, Math.round(Math.toDegrees(Math.atan(slope))))).withStyle(ChatFormatting.GRAY)));
        double[] near = ras.nearestChannel(x + 0.5, z + 0.5, p.valleyRadius);
        double[] lake = ras.nearestLake(x + 0.5, z + 0.5, p.valleyRadius);
        String what = "river";
        if (lake != null && (near == null || lake[0] < near[0])) {   // lakes carve their shores the same way
            near = lake;
            what = "lake";
        }
        if (near == null) {
            out.add(Component.literal("  no river or lake within " + Math.round(p.valleyRadius) + " blocks: nothing is carved here").withStyle(ChatFormatting.GRAY));
        } else {
            ColumnPatch patch = model.chunk(x >> 4, z >> 4);
            int i = ((z & 15) << 4) | (x & 15);
            double[] ts = new double[3];
            r.sampler.sample(x + 0.5, z + 0.5, ts);
            int natural = p.seaTopY + (int) Math.floor(ts[0] + ts[1]);
            int waterY = p.seaTopY + (int) near[1];
            String where = near[0] <= 0 ? "  in the " + what + " (water y " + waterY + ")"
                : String.format(java.util.Locale.ROOT, "  %d blocks from the %s (water y %d); natural ground about y %d, ground now y %d",
                    Math.round(near[0]), what, waterY, natural, patch.groundY[i]);
            out.add(Component.literal(where).withStyle(ChatFormatting.GRAY));
        }
        return out;
    }

    /**
     * Two small maps around (x, z), every 24 node spacings (384 blocks at
     * horizontal scale 1; the values change over thousands of blocks):
     * straightness and carve size as digits 0-9, coloured from aqua (0) to
     * red (9); the centre (you) underlined.
     */
    public static List<Component> map(WorldModel model, int x, int z) {
        List<Component> out = new ArrayList<>();
        int step = (int) Math.round(24 * model.settings.cellSize()), half = 4;
        out.add(Component.literal("Valley shape around x " + x + ", z " + z + ", one digit every " + step
            + " blocks (north up, you underlined):").withStyle(ChatFormatting.GOLD));
        for (int kind = 0; kind < 2; kind++) {
            out.add(Component.literal(kind == 0 ? "Straightness (0 = 0.10, most S-shaped ... 9 = 1, straight cut):"
                : "Carve size (0 = 0.10, a gorge ... 9 = 1, wide):").withStyle(ChatFormatting.WHITE));
            for (int dz = -half; dz <= half; dz++) {
                MutableComponent row = Component.literal("  ");
                for (int dx = -half; dx <= half; dx++) {
                    int px = x + dx * step, pz = z + dz * step;
                    RiverRasterizer ras = model.regionAt(px + 0.5, pz + 0.5).rasterizer;
                    double v = kind == 0
                        ? (ras.valleyStraightness(px + 0.5, pz + 0.5) - RiverRasterizer.MIN_STRAIGHTNESS) / (1 - RiverRasterizer.MIN_STRAIGHTNESS)
                        : (ras.valleyCarveSize(px + 0.5, pz + 0.5) - RiverRasterizer.MIN_CARVE_SIZE) / (RiverRasterizer.MAX_CARVE_SIZE - RiverRasterizer.MIN_CARVE_SIZE);
                    int digit = (int) Math.round(Math.max(0, Math.min(1, v)) * 9);
                    MutableComponent cell = Component.literal(String.valueOf(digit)).withStyle(COLOURS[digit]);
                    if (dx == 0 && dz == 0) cell = cell.withStyle(ChatFormatting.UNDERLINE, ChatFormatting.BOLD);
                    row.append(cell).append(Component.literal(" "));
                }
                out.add(row);
            }
        }
        return out;
    }

    private static final ChatFormatting[] COLOURS = {
        ChatFormatting.AQUA, ChatFormatting.AQUA, ChatFormatting.DARK_AQUA, ChatFormatting.GREEN, ChatFormatting.GREEN,
        ChatFormatting.YELLOW, ChatFormatting.YELLOW, ChatFormatting.GOLD, ChatFormatting.RED, ChatFormatting.RED};
}
