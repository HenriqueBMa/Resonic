package core.terrain;

import java.util.Locale;

/**
 * Diagnostic: how much land the map's Plateau layer (Region.plateauField)
 * covers, and what made it: inside one of RegionLayout's plateau discs, behind
 * a cliff coast (Coast), or neither (high flat land the erosion left, mostly
 * round mountain ranges). Over a few regions of a few seeds, new-world
 * settings (smallPlateaus and fewerPlateaus on; -Dold=true for fewerPlateaus off).
 *
 *   java [-Dold=true] -cp build/classes/java/main core.terrain.PlateauDiag [seed ...]
 *
 * Written 2026-11-28, when halving the plateau discs changed little on the map
 * (the user: "last time I asked you this nothing changed").
 */
public final class PlateauDiag {
    public static void main(String[] args) {
        long[] seeds = args.length > 0 ? java.util.Arrays.stream(args).mapToLong(Long::parseLong).toArray() : new long[] {2026, 0, 12345, 777};
        long land = 0, plat = 0, inDisc = 0, behindCliff = 0, other = 0, discLand = 0, coreN = 0;
        // By distance to the nearest range crest (range widths) and by height above the sea (base blocks).
        double[] dLim = {1, 2, 3, 5, 1e18}, eLim = {20, 40, 60, 80, 100, 130, 1e18};
        long[] dLand = new long[dLim.length], dPlat = new long[dLim.length], eLand = new long[eLim.length], ePlat = new long[eLim.length];
        for (long seed : seeds) {
            WorldSettings s = new WorldSettings();
            s.smallPlateaus = true;
            s.fewerPlateaus = !Boolean.getBoolean("old");                    // -Dold=true: as worlds made before fewerPlateaus
            if (Boolean.getBoolean("nocliff")) s.cliffShare = 0;              // -Dnocliff=true: no raised land behind cliff coasts (Coast.raise)
            s.freeze();
            WorldModel w = new WorldModel(seed, s);
            for (int rz = -1; rz <= 1; rz++) for (int rx = -1; rx <= 1; rx++) {
                Region r = w.region(rx, rz);
                RegionLayout lay = new RegionLayout(seed, rx, rz, r.n, s.landType, s.landSizeBlocks / s.cellSize(), s.smallPlateaus);
                float[] p = r.plateauField(), core = r.plateauCore();
                for (int k = 0; k < p.length; k++) if (r.height[k] >= 0 && core[k] >= 0.5) coreN++;
                for (int j = 0; j < r.n; j++) for (int i = 0; i < r.n; i++) {
                    int k = j * r.n + i;
                    if (r.height[k] < 0) continue;
                    land++;
                    boolean disc = lay.plateauMask(i + 0.5, j + 0.5) > 0.2;
                    if (disc) discLand++;
                    double d = lay.rangeDistance(i + 0.5, j + 0.5), e = r.height[k] / s.yScale;
                    int db = 0, eb = 0;
                    while (d >= dLim[db]) db++;
                    while (e >= eLim[eb]) eb++;
                    dLand[db]++;
                    eLand[eb]++;
                    if (p[k] < 0.5) continue;
                    plat++;
                    dPlat[db]++;
                    ePlat[eb]++;
                    if (disc) inDisc++;
                    else if (r.coast != null && r.coast.cliff[k] > 0.3) behindCliff++;
                    else other++;
                }
            }
        }
        System.out.printf(Locale.ROOT, "land nodes %d: Plateau layer %.1f %% of land; plateau discs cover %.1f %% of land%n",
            land, 100.0 * plat / land, 100.0 * discLand / land);
        System.out.printf(Locale.ROOT, "plateau itself (before the layer widens it by %d nodes and blurs it): %.1f %% of land%n", Region.PL_GROW, 100.0 * coreN / land);
        System.out.printf(Locale.ROOT, "of the Plateau layer: in a disc %.1f %%, behind a cliff coast %.1f %%, other high flat land %.1f %%%n",
            100.0 * inDisc / plat, 100.0 * behindCliff / plat, 100.0 * other / plat);
        String[] dName = {"<1", "1-2", "2-3", "3-5", "5+"};
        System.out.println("by distance to a range crest (range widths): share of land there, plateau share of it, share of all plateau");
        for (int b = 0; b < dLim.length; b++) System.out.printf(Locale.ROOT, "  %-4s land %5.1f %%  plateau %5.1f %%  of plateaus %5.1f %%%n",
            dName[b], 100.0 * dLand[b] / land, 100.0 * dPlat[b] / Math.max(1, dLand[b]), 100.0 * dPlat[b] / plat);
        String[] eName = {"<20", "20-40", "40-60", "60-80", "80-100", "100-130", "130+"};
        System.out.println("by height above the sea (base blocks):");
        for (int b = 0; b < eLim.length; b++) System.out.printf(Locale.ROOT, "  %-7s land %5.1f %%  plateau %5.1f %%  of plateaus %5.1f %%%n",
            eName[b], 100.0 * eLand[b] / land, 100.0 * ePlat[b] / Math.max(1, eLand[b]), 100.0 * ePlat[b] / plat);
    }
}
