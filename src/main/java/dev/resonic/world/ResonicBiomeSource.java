package dev.resonic.world;

import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Optional;
import java.util.stream.Stream;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;

/**
 * Biomes are chosen by a normal climate-table biome source (by default
 * vanilla's overworld table), but the climate it looks up is Resonic's.
 *
 * How: this class only forwards. The Climate.Sampler it is handed is the one
 * of the world's RandomState, whose temperature / humidity / continentalness /
 * erosion / weirdness entries are our ClimateDensity functions (see the noise
 * settings JSON) and whose depth entry is our surface function. So ALL biome
 * tuning lives in core.terrain.WorldModel.climate, expressed in vanilla's
 * parameter conventions, and a mod or datapack that adds biomes to the table
 * gets them placed by the same rules (their swamp where ours is, and so on).
 *
 * JSON: {"type":"resonic:biomes","source":{"type":"minecraft:multi_noise","preset":"minecraft:overworld"}}
 * "source" may be any biome source; if it is left out (worlds saved by older
 * versions of the mod) the vanilla overworld table is used.
 */
public final class ResonicBiomeSource extends BiomeSource {
    public static final MapCodec<ResonicBiomeSource> CODEC = RecordCodecBuilder.mapCodec(i -> i.group(
        BiomeSource.CODEC.optionalFieldOf("source").forGetter(s -> Optional.of(s.source)),
        RegistryOps.<MultiNoiseBiomeSourceParameterList, ResonicBiomeSource>retrieveGetter(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
    ).apply(i, (source, lists) -> new ResonicBiomeSource(source.orElseGet(
        () -> MultiNoiseBiomeSource.createFromPreset(lists.getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD))))));

    private final BiomeSource source;

    private ResonicBiomeSource(BiomeSource source) {
        this.source = source;
    }

    @Override
    protected MapCodec<? extends BiomeSource> codec() {
        return CODEC;
    }

    @Override
    protected Stream<Holder<Biome>> collectPossibleBiomes() {
        return source.possibleBiomes().stream();
    }

    @Override
    public Holder<Biome> getNoiseBiome(int qx, int qy, int qz, Climate.Sampler sampler) {
        BiomePalettes p = palettes(sampler);
        if (p == null) return source.getNoiseBiome(qx, qy, qz, sampler);
        return p.pick(sampler.sample(qx, qy, qz), net.minecraft.core.QuartPos.toBlock(qx), net.minecraft.core.QuartPos.toBlock(qz));
    }

    /** Biome palettes (BiomePalettes), made on first use; null where off or the table is not a climate table. */
    private volatile BiomePalettes palettes;
    private volatile boolean palettesChecked;

    /** The palettes of this world (sampler: the world's climate sampler), or null. */
    public BiomePalettes palettes(Climate.Sampler sampler) {
        if (palettesChecked) return palettes;
        synchronized (this) {
            if (!palettesChecked) {
                core.terrain.WorldModel model = modelOf(sampler.continentalness());
                if (model != null && model.settings.biomePalettes && source instanceof MultiNoiseBiomeSource table)
                {
                    palettes = new BiomePalettes(model.seed, model.settings.paletteSizeBlocks, table.parameters());
                    for (BiomePalettes.Category c : palettes.categories)
                        dev.resonic.Resonic.LOGGER.info("Biome palette category {}: {}", c.name(),
                            String.join(", ", c.biomes().stream().map(BiomePalettes::name).toList()));
                }
                palettesChecked = true;
            }
            return palettes;
        }
    }

    /**
     * Horizontal biome search (vanilla: stronghold placement, a land biome
     * within 112 blocks of each of 128 ring positions reaching tens of
     * thousands of blocks out). Every real lookup there generates the
     * Resonic region holding it (about a second and 60 MB; six are kept), and
     * the worker threads doing the 128 searches at world load kept pushing
     * each other's regions out and generating them again: several minutes
     * before a new world could be played (the user, 2026-11-21; 97 % of the
     * server's time in a profile).
     *
     * So when the wanted set is "land" (it holds most of the possible land
     * biomes and no ocean, as stronghold_biased_to does), the search uses
     * WorldModel.coarseLand, the planned continents, which needs no region:
     * vanilla's loop, with each candidate land or not by that test, and a
     * land biome of the set returned with the position (the stronghold code
     * uses only the position). Deterministic, so strongholds stay where they
     * were from one session to the next. Any other search (a particular
     * biome) runs as vanilla's. Rejected: answering from cached regions when
     * there (positions would depend on what was loaded before); a bigger
     * cache (60 MB a region, and the rings touch dozens).
     */
    @Override
    public com.mojang.datafixers.util.Pair<net.minecraft.core.BlockPos, Holder<Biome>> findBiomeHorizontal(
            int x, int y, int z, int radius, int interval, java.util.function.Predicate<Holder<Biome>> allowed,
            net.minecraft.util.RandomSource random, boolean closest, Climate.Sampler sampler) {
        core.terrain.WorldModel model = modelOf(sampler.continentalness());
        Holder<Biome> land = model == null ? null : landRepresentative(allowed);
        if (land == null) return super.findBiomeHorizontal(x, y, z, radius, interval, allowed, random, closest, sampler);
        int qx0 = net.minecraft.core.QuartPos.fromBlock(x), qz0 = net.minecraft.core.QuartPos.fromBlock(z);
        int qr = net.minecraft.core.QuartPos.fromBlock(radius);
        com.mojang.datafixers.util.Pair<net.minecraft.core.BlockPos, Holder<Biome>> found = null;
        int count = 0;
        for (int r = closest ? 0 : qr; r <= qr; r += interval) {
            for (int dz = -r; dz <= r; dz += interval) {
                boolean edgeZ = Math.abs(dz) == r;
                for (int dx = -r; dx <= r; dx += interval) {
                    if (closest && !edgeZ && Math.abs(dx) != r) continue;
                    int bx = net.minecraft.core.QuartPos.toBlock(qx0 + dx), bz = net.minecraft.core.QuartPos.toBlock(qz0 + dz);
                    if (!model.coarseLand(bx + 2, bz + 2)) continue;
                    if (found == null || random.nextInt(count + 1) == 0) {
                        found = com.mojang.datafixers.util.Pair.of(new net.minecraft.core.BlockPos(bx, y, bz), land);
                        if (closest) return found;
                    }
                    count++;
                }
            }
        }
        return found;
    }

    /**
     * A biome of the wanted set standing for "land", if the set means land:
     * it holds at least half the possible non-ocean, non-river biomes and no
     * ocean. Else null.
     */
    private Holder<Biome> landRepresentative(java.util.function.Predicate<Holder<Biome>> allowed) {
        int landAll = 0, landIn = 0;
        Holder<Biome> first = null;
        for (Holder<Biome> h : possibleBiomes()) {
            boolean ocean = h.is(net.minecraft.tags.BiomeTags.IS_OCEAN) || h.is(net.minecraft.tags.BiomeTags.IS_DEEP_OCEAN);
            boolean in = allowed.test(h);
            if (ocean) {
                if (in) return null;
                continue;
            }
            if (h.is(net.minecraft.tags.BiomeTags.IS_RIVER) || h.is(net.minecraft.tags.BiomeTags.IS_BEACH)) continue;
            landAll++;
            if (in) {
                landIn++;
                if (first == null) first = h;
            }
        }
        return landAll > 0 && 2 * landIn >= landAll ? first : null;
    }

    /** The world model behind a climate density function (unwrapping Minecraft's markers), or null. */
    private static core.terrain.WorldModel modelOf(net.minecraft.world.level.levelgen.DensityFunction f) {
        for (int i = 0; i < 8 && f != null; i++) {
            if (f instanceof dev.resonic.world.density.ResonicDensity r) return r.model();
            if (f instanceof net.minecraft.world.level.levelgen.DensityFunctions.MarkerOrMarked m) f = m.wrapped();
            else if (f instanceof net.minecraft.world.level.levelgen.DensityFunctions.HolderHolder h) f = h.function().value();
            else return null;
        }
        return null;
    }

    /** The biome source this one forwards to (for tools: /resonic map looks biomes up in its table directly). */
    public BiomeSource inner() {
        return source;
    }
}
