package dev.resonic.world;

import core.terrain.WorldModel;
import core.terrain.WorldSettings;
import dev.resonic.Resonic;
import dev.resonic.config.ResonicConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.LevelResource;

/**
 * Owns the WorldModel instances of the running server. One model per
 * (seed, minY, height); in practice one per server.
 *
 * Static state is acceptable here: a JVM hosts one server at a time. It is
 * cleared when the server stops (the integrated server restarts in-process).
 */
public final class WorldModels {
    private WorldModels() {}

    private record Key(long seed, int minY, int height) {}

    private static final ConcurrentHashMap<Key, WorldModel> MODELS = new ConcurrentHashMap<>();
    private static volatile ResonicConfig worldConfig;

    private static Path globalConfigFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("resonic.json");
    }

    /** Freezes the config into the world folder on first start; afterwards only that copy is read. */
    public static void onServerStarting(MinecraftServer server) {
        MODELS.clear();
        VillageSites.clear();
        Path worldFile = server.getWorldPath(LevelResource.ROOT).resolve("resonic.json");
        try {
            boolean fresh = !Files.exists(worldFile);
            ResonicConfig c = fresh ? ResonicConfig.loadOrCreate(globalConfigFile()) : ResonicConfig.load(worldFile);
            // A new world gets the random origin unless the file says otherwise;
            // an existing world without the field keeps (0, 0) where it was.
            if (fresh && c.random_origin == null) c.random_origin = true;
            if (fresh && c.auto_headroom == null) c.auto_headroom = true;   // new worlds: room above the mountains
            if (fresh && c.deep_oceans == null) c.deep_oceans = true;       // new worlds: oceans down to deepslate
            if (fresh && c.small_plateaus == null) c.small_plateaus = true; // new worlds: fewer, smaller plateaus
            if (fresh && c.fewer_plateaus == null) c.fewer_plateaus = true; // new worlds: half the plateaus (most basins without the cliff-coast raise)
            if (fresh && c.biomes_v2 == null) c.biomes_v2 = true;           // new worlds: bigger deserts, no small pale gardens
            if (fresh && c.small_cave_mouths == null) c.small_cave_mouths = true; // new worlds: caves open the surface only through small mouths
            if (fresh && c.flat_villages == null) c.flat_villages = true;   // new worlds: villages move off steep ground
            if (fresh && c.deltas_v2 == null) c.deltas_v2 = true;           // new worlds: tide deltas split their river once, no detached islands
            if (fresh && c.gentle_falls == null) c.gentle_falls = true;     // new worlds: small river drops become slopes
            if (fresh && c.village_bridges == null) c.village_bridges = true; // new worlds: bridges where village streets cross rivers
            if (fresh && c.big_villages == null) c.big_villages = true;       // new worlds: villages 10 steps deep, 90 blocks out
            if (fresh && c.village_interiors == null) c.village_interiors = true; // new worlds: no hillside ground inside village houses
            if (fresh && c.snow_taper == null) c.snow_taper = true;             // new worlds: snow thins towards warmer biomes
            if (fresh && c.new_bridges == null) c.new_bridges = true;           // new worlds: the new village bridges
            if (fresh && c.no_empty_villages == null) c.no_empty_villages = true;   // new worlds: no villages without homes
            if (fresh && c.solid_powder_snow == null) c.solid_powder_snow = true;   // new worlds: no powder snow on top of the ground
            if (fresh && c.soft_house_cuts == null) c.soft_house_cuts = true;       // new worlds: the hill cut back round village buildings
            if (fresh && c.short_bridge_paths == null) c.short_bridge_paths = true; // new worlds: bridge paths end near the bank
            if (fresh && c.real_shore_beaches == null) c.real_shore_beaches = true; // new worlds: no beach strips out at sea
            if (fresh && c.no_steep_streets == null) c.no_steep_streets = true;     // new worlds: no streets up very steep ground
            if (fresh && c.old_growth_taiga_villages == null) c.old_growth_taiga_villages = true;   // new worlds: taiga villages in old-growth taiga
            if (fresh && c.fewer_path_patches == null) c.fewer_path_patches = true;       // new worlds: fewer patches in village paths
            if (fresh && c.rocky_steep_slopes == null) c.rocky_steep_slopes = true;       // new worlds: bare rock on very steep slopes
            if (fresh && c.plate_mushroom_islands == null) c.plate_mushroom_islands = true;   // new worlds: mushroom islands in plate worlds
            if (fresh && c.inland_sea_lakes == null) c.inland_sea_lakes = true;           // new worlds: small enclosed seas are lakes
            // Settings from the Customize screen travel inside the overworld's
            // generator (level.dat) and win over the file.
            LevelStem overworld = server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM).getValue(LevelStem.OVERWORLD);
            if (overworld != null && overworld.generator() instanceof ResonicChunkGenerator g && g.custom().isPresent()) {
                ResonicCustom custom = g.custom().get();
                c.xz_scale = custom.xzScale();
                c.land_type = custom.landType();
                c.land_size_blocks = custom.landSizeBlocks();
                if (custom.yScale() > 0) c.y_scale = new com.google.gson.JsonPrimitive(custom.yScale());
                custom.options().ifPresent(o -> o.applyTo(c));   // More Options, if they were set
                if (custom.centerX() != 0 || custom.centerZ() != 0) { c.center_x = custom.centerX(); c.center_z = custom.centerZ(); }
            } else if (fresh) {
                // Not customized: the land type the Customize screen shows (ResonicCustom.DEFAULT), not an old
                // global file's (the user, 2026-12-06: "I was loading a plates world"; the file still said
                // continents from before plates became the default, so the world was made as continents).
                c.land_type = ResonicCustom.DEFAULT.landType();
            }
            worldConfig = c;
            if (fresh) {
                c.save(worldFile);
                Resonic.LOGGER.info("Froze Resonic settings into {}", worldFile);
            }
        } catch (Exception e) {
            Resonic.LOGGER.error("Could not read or write {}, using defaults", worldFile, e);
            worldConfig = new ResonicConfig();
        }
    }

    public static void onServerStopped() {
        MODELS.clear();
        VillageSites.clear();
        VillageBridges.clear();
        worldConfig = null;
    }

    /** Drops the model of (seed, minY, height), and what other classes keep of it (BorderStatsRun's other seeds). */
    public static void forget(long seed, int minY, int height) {
        WorldModel m = MODELS.remove(new Key(seed, minY, height));
        if (m == null) return;
        VillageSites.forget(m);
        VillageBridges.forget(m);
    }

    /**
     * While true on this thread, models made by get are placed as in a NEW
     * world: (0, 0), where a new world spawns (MinecraftServerMixin), moved to
     * a random inland spot (random_origin on), and no new centre, whatever
     * this world's own file says (BorderStatsRun's other seeds: the user,
     * 2026-12-05, the sample's centre must be "adjusted to be in land as it is
     * in game").
     */
    public static final ThreadLocal<Boolean> NEW_WORLD_ORIGIN = ThreadLocal.withInitial(() -> false);

    public static WorldModel get(long seed, int minY, int height) {
        boolean newOrigin = NEW_WORLD_ORIGIN.get();
        return MODELS.computeIfAbsent(new Key(seed, minY, height), k -> {
            ResonicConfig c = worldConfig;
            if (c == null) {
                // A RandomState was created outside a running server (data generation,
                // tools). Not expected in normal play.
                Resonic.LOGGER.warn("Resonic model requested before the world config was loaded; using the global config");
                c = ResonicConfig.loadOrCreate(globalConfigFile());
            }
            if (newOrigin) {
                com.google.gson.Gson g = new com.google.gson.Gson();
                c = g.fromJson(g.toJson(c), ResonicConfig.class);   // a copy: the world's own stays as it is
                c.random_origin = true;
                c.center_x = null;
                c.center_z = null;
            }
            WorldSettings s = c.toSettings(minY, height);
            double needed = 63 + 233 * s.yScale + 24;
            if (needed > minY + height + 1) {
                Resonic.LOGGER.warn("y_scale {} needs a build limit of about {}, but this dimension ends at {}. "
                    + "Mountains will be compressed. Pick a taller Resonic world type.", s.yScale, (int) needed, minY + height);
            }
            Resonic.LOGGER.info("Resonic world model: seed {}, xz scale {}, y scale {}, y {}..{}, region {} blocks, land {}{}",
                seed, s.xzScale, s.yScale, minY, minY + height, (int) s.regionSize(), c.land_type,
                s.landType == WorldSettings.LAND_CONTINENTS ? "" : " about " + (int) s.landSizeBlocks + " blocks");
            WorldModel m = new WorldModel(seed, s);
            if (s.shiftX != 0 || s.shiftZ != 0) {
                Resonic.LOGGER.info("Resonic origin: world 0 0 is {} {} from the middle of region 0 (new centre {} {})", (int) s.shiftX, (int) s.shiftZ, (int) s.centerX, (int) s.centerZ);
            }
            return m;
        });
    }
}
