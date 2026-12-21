package core.terrain;

import core.rivers.ColumnPatch;
import core.rivers.RiverDemo;

/**
 * Diagnostic: renders the final columns around a block position as a shaded
 * relief PNG (1 pixel per block, same look as terrain_detail.png).
 *
 *   java -cp out/classes core.terrain.DetailPng <seed> <x> <z> [size [yScale [xzScale]]] [out.png]
 */
public final class DetailPng {
    public static void main(String[] args) throws Exception {
        long seed = Long.parseLong(args[0]);
        int x = Integer.parseInt(args[1]), z = Integer.parseInt(args[2]);
        int size = args.length > 3 ? Integer.parseInt(args[3]) : 256;
        WorldSettings s = new WorldSettings();
        if (args.length > 5) s.xzScale = Double.parseDouble(args[5]);
        if (args.length > 4) {
            s.yScale = Double.parseDouble(args[4]);
            s.maxY = (int) Math.ceil((63 + 257 * s.yScale) / 16.0) * 16;
            s.minY = -64;                                             // as every Resonic height tier
        }
        s.freeze();
        String out = args.length > 6 ? args[6] : "out/detail.png";
        Region r = new WorldModel(seed, s).regionAt(x, z);
        ColumnPatch p = r.rasterizer.rasterize(x - size / 2, z - size / 2, size, size);
        RiverDemo.writeDetail(p, s.rivers, out);
        System.out.println("wrote " + out);
    }
}
