package dev.resonic;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import core.rivers.ColumnPatch;
import core.terrain.ParamMap;
import core.terrain.WorldModel;
import dev.resonic.world.MapExport;
import dev.resonic.world.ResonicBiomeSource;
import dev.resonic.world.ResonicChunkGenerator;
import dev.resonic.world.SelfCheck;
import dev.resonic.world.ValleyInfo;
import dev.resonic.world.WorldModels;
import dev.resonic.world.density.ClimateDensity;
import dev.resonic.world.density.ShieldDensity;
import dev.resonic.world.density.SurfaceDensity;
import dev.resonic.world.density.SurfaceLevelDensity;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Resonic implements ModInitializer {
    public static final String MOD_ID = "resonic";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    /**
     * Who may run /resonic commands (the user, 2026-11-28: "prevent players
     * without op from running resonic commands in a server"): operators
     * (vanilla's game-master level, as /gamemode), and in singleplayer or a LAN
     * world the player hosting it, even with cheats off (the map and the
     * village page are how the mod's own author looks at a world). Every
     * /resonic registration carries this: Brigadier merges them into one
     * "resonic" node and keeps the first one's requirement.
     * Rejected: vanilla's check alone (a singleplayer world without cheats
     * would lose /resonic map).
     */
    static boolean mayUseCommands(net.minecraft.commands.CommandSourceStack source) {
        if (Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(source)) return true;
        var player = source.getPlayer();
        return player != null && !source.getServer().isDedicatedServer() && source.getServer().isSingleplayerOwner(player.nameAndId());
    }

    @Override
    public void onInitialize() {
        Registry.register(BuiltInRegistries.CHUNK_GENERATOR, id("noise"), ResonicChunkGenerator.CODEC);
        Registry.register(BuiltInRegistries.BIOME_SOURCE, id("biomes"), ResonicBiomeSource.CODEC);
        Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE, id("surface"), SurfaceDensity.CODEC.codec());
        Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE, id("surface_level"), SurfaceLevelDensity.CODEC.codec());
        Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE, id("shield"), ShieldDensity.CODEC.codec());
        Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE, id("climate"), ClimateDensity.CODEC.codec());
        // Village bridges are pieces of the village (VillageJigsaw), saved with it.
        dev.resonic.world.VillageBridgePiece.TYPE = Registry.register(BuiltInRegistries.STRUCTURE_PIECE, id("village_bridge"),
            (net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType.ContextlessType) dev.resonic.world.VillageBridgePiece::new);

        // /resonic villagesim: the nearest village laid out again, step by step, as a page (VillageSim).
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal("villagesim")
                .executes(ctx -> dev.resonic.world.VillageSim.run(ctx.getSource())))));

        ServerLifecycleEvents.SERVER_STARTING.register(WorldModels::onServerStarting);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> WorldModels.onServerStopped());
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_WORLD_TICK.register(dev.resonic.world.BoatLift::tick);

        // /resonic column : what the generator intends for the column you stand in.
        // Compare with the blocks you see; any difference is a bug in the mod, not in core/.
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal("column").executes(ctx -> {
                var source = ctx.getSource();
                WorldModel model = ResonicChunkGenerator.modelOf(source.getLevel().getChunkSource().randomState());
                if (model == null) {
                    source.sendFailure(Component.literal("This dimension is not generated by Resonic."));
                    return 0;
                }
                BlockPos p = BlockPos.containing(source.getPosition());
                ColumnPatch patch = model.chunk(p.getX() >> 4, p.getZ() >> 4);
                int i = ((p.getZ() & 15) << 4) | (p.getX() & 15);
                String water = patch.hasWater(i) ? String.valueOf(patch.waterY[i]) : "none";
                WorldModel.ClimateSample c = model.gameClimate(p.getX(), p.getZ());
                var ras = model.regionAt(p.getX() + 0.5, p.getZ() + 0.5).rasterizer;
                String msg = "x=" + p.getX() + " z=" + p.getZ() + "  ground y=" + patch.groundY[i] + "  water y=" + water
                    + "  flags=" + flagNames(patch.flags[i])
                    + String.format(java.util.Locale.ROOT, "  climate: temperature %.2f humidity %.2f continentalness %.2f erosion %.2f weirdness %.2f",
                        c.temperature, c.humidity, c.continentalness, c.erosion, c.weirdness)
                    + String.format(java.util.Locale.ROOT, "  valley: straightness %.2f carve size %.2f",
                        ras.valleyStraightness(p.getX() + 0.5, p.getZ() + 0.5), ras.valleyCarveSize(p.getX() + 0.5, p.getZ() + 0.5))
                    + "  (y scale " + model.settings.yScale + ", xz scale " + model.settings.xzScale + ")";
                source.sendSuccess(() -> Component.literal(msg), false);
                return Command.SINGLE_SUCCESS;
            }))));

        // /resonic volcanoes : the nearest volcanic centres (plate worlds), each with a
        // click-to-fill teleport command.
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal("volcanoes").executes(ctx -> {
                var source = ctx.getSource();
                WorldModel model = ResonicChunkGenerator.modelOf(source.getLevel().getChunkSource().randomState());
                if (model == null) {
                    source.sendFailure(Component.literal("This dimension is not generated by Resonic."));
                    return 0;
                }
                if (!model.settings.plateContinents) {
                    source.sendFailure(Component.literal("Volcanoes exist only in worlds with Land: Plates."));
                    return 0;
                }
                BlockPos p = BlockPos.containing(source.getPosition());
                var list = model.volcanoesNear(p.getX() + 0.5, p.getZ() + 0.5, 12000, 10);
                if (list.isEmpty()) {
                    source.sendSuccess(() -> Component.literal("No volcano within 12000 blocks."), false);
                    return Command.SINGLE_SUCCESS;
                }
                source.sendSuccess(() -> Component.literal("Nearest volcanoes (click a line to fill in a teleport):").withStyle(net.minecraft.ChatFormatting.GOLD), false);
                for (var v : list) {
                    String size = v.cones() > 1 ? v.cones() + " cones, tallest " + v.height() + " blocks" : v.height() + " blocks tall, " + (2 * v.radius()) + " across";
                    String tp = "/tp @s " + v.x() + " ~ " + v.z();
                    var line = Component.literal("  " + v.distance() + " blocks: " + v.kind() + " (" + v.age() + "), " + size + " at x " + v.x() + ", z " + v.z())
                        .withStyle(s -> s.withColor(v.active() ? net.minecraft.ChatFormatting.RED : net.minecraft.ChatFormatting.WHITE)
                            .withClickEvent(new net.minecraft.network.chat.ClickEvent.SuggestCommand(tp))
                            .withHoverEvent(new net.minecraft.network.chat.HoverEvent.ShowText(Component.literal(tp))));
                    source.sendSuccess(() -> line, false);
                }
                return Command.SINGLE_SUCCESS;
            }))));

        // /resonic impacts : the nearest meteorite impact craters (plate worlds), apart from
        // the volcanoes (the user, 2026-12-05: "/resonic volcanoes is poiting to impact
        // craters, it should be a seperate thing"), with a click-to-fill teleport command.
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal("impacts").executes(ctx -> {
                var source = ctx.getSource();
                WorldModel model = ResonicChunkGenerator.modelOf(source.getLevel().getChunkSource().randomState());
                if (model == null) {
                    source.sendFailure(Component.literal("This dimension is not generated by Resonic."));
                    return 0;
                }
                if (!model.settings.plateContinents) {
                    source.sendFailure(Component.literal("Impact craters exist only in worlds with Land: Plates."));
                    return 0;
                }
                BlockPos p = BlockPos.containing(source.getPosition());
                var list = model.impactCraters(p.getX() + 0.5, p.getZ() + 0.5, 12000, 10);
                if (list.isEmpty()) {
                    source.sendSuccess(() -> Component.literal("No impact crater within 12000 blocks."), false);
                    return Command.SINGLE_SUCCESS;
                }
                source.sendSuccess(() -> Component.literal("Nearest impact craters (age 0 fresh .. 1 old; click a line to fill in a teleport):").withStyle(net.minecraft.ChatFormatting.GOLD), false);
                for (var v : list) {
                    String tp = "/tp @s " + v.x() + " ~ " + v.z();
                    var line = Component.literal("  " + v.distance() + " blocks: " + v.meteorite() + " meteorite, age " + String.format(java.util.Locale.ROOT, "%.2f", v.age())
                            + ", " + v.across() + " across, " + v.depth() + " deep at x " + v.x() + ", z " + v.z())
                        .withStyle(s -> s.withColor(v.age() < 0.15 ? net.minecraft.ChatFormatting.YELLOW : net.minecraft.ChatFormatting.WHITE)
                            .withClickEvent(new net.minecraft.network.chat.ClickEvent.SuggestCommand(tp))
                            .withHoverEvent(new net.minecraft.network.chat.HoverEvent.ShowText(Component.literal(tp))));
                    source.sendSuccess(() -> line, false);
                }
                return Command.SINGLE_SUCCESS;
            }))));

        // /resonic valley [x z] : how river valleys are shaped here (straightness,
        // carve size; see RiverRasterizer.valleyHeight). /resonic valley map : both
        // values on a small map around you.
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal("valley")
                .executes(ctx -> {
                    BlockPos p = BlockPos.containing(ctx.getSource().getPosition());
                    return valley(ctx.getSource(), p.getX(), p.getZ(), false);
                })
                .then(Commands.literal("map").executes(ctx -> {
                    BlockPos p = BlockPos.containing(ctx.getSource().getPosition());
                    return valley(ctx.getSource(), p.getX(), p.getZ(), true);
                }))
                .then(Commands.argument("pos", ColumnPosArgument.columnPos()).executes(ctx -> {
                    var pos = ColumnPosArgument.getColumnPos(ctx, "pos");
                    return valley(ctx.getSource(), pos.x(), pos.z(), false);
                })))));

        // /resonic verify : generate chunks around you (river and lake chunks first)
        // and compare their blocks with the generator's intent. See SelfCheck.
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal("verify").executes(ctx -> {
                var source = ctx.getSource();
                WorldModel model = ResonicChunkGenerator.modelOf(source.getLevel().getChunkSource().randomState());
                if (model == null) {
                    source.sendFailure(Component.literal("This dimension is not generated by Resonic."));
                    return 0;
                }
                BlockPos p = BlockPos.containing(source.getPosition());
                SelfCheck.Result r = SelfCheck.run(source.getLevel(), model, p.getX() >> 4, p.getZ() >> 4, 12, 48);
                SelfCheck.log(r);
                source.sendSuccess(() -> Component.literal((r.ok() ? "PASSED: " : "FAILED: ") + r.summary()), false);
                return r.ok() ? Command.SINGLE_SUCCESS : 0;
            }))));

        // /resonic centre (or center): what to enter to remake this world with where you
        // stand as its 0, 0 (WorldSettings.centerX; the user, 2026-12-04: "remake the world
        // with that spot as the new 0,0"). A world already recentred adds its own centre.
        for (String word : new String[] {"centre", "center"}) {
            CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal(word).executes(ctx -> {
                    var source = ctx.getSource();
                    WorldModel model = ResonicChunkGenerator.modelOf(source.getLevel().getChunkSource().randomState());
                    if (model == null) {
                        source.sendFailure(Component.literal("This dimension is not generated by Resonic."));
                        return 0;
                    }
                    BlockPos p = BlockPos.containing(source.getPosition());
                    int cx = (int) Math.round(model.settings.centerX) + p.getX(), cz = (int) Math.round(model.settings.centerZ) + p.getZ();
                    for (String line : new String[] {
                        "To remake this world with where you stand as 0, 0:",
                        "1. Create a new world with seed " + model.seed + " and the same Resonic settings (Re-Create on this world keeps them).",
                        "2. In Customize > More Options set New centre X to " + cx + " and Z to " + cz + " (or center_x / center_z in resonic.json).",
                        "The continents, mountains, rivers, lakes and volcanoes come out the same, moved; small bumps, caves, ores and trees differ.",
                        "This spot lands within " + (int) (model.settings.cellSize() / 2) + " blocks of 0, 0." }) {
                        source.sendSuccess(() -> Component.literal(line), false);
                    }
                    return Command.SINGLE_SUCCESS;
                }))));
        }

        // /resonic biomes : share of each biome within 4096 blocks of you (asks the
        // biome source only; no chunks are generated). See SelfCheck.census.
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal("biomes").executes(ctx -> {
                var source = ctx.getSource();
                WorldModel model = ResonicChunkGenerator.modelOf(source.getLevel().getChunkSource().randomState());
                if (model == null) {
                    source.sendFailure(Component.literal("This dimension is not generated by Resonic."));
                    return 0;
                }
                BlockPos p = BlockPos.containing(source.getPosition());
                for (String line : SelfCheck.census(source.getLevel(), model, p.getX(), p.getZ(), 4096, 128)) {
                    source.sendSuccess(() -> Component.literal(line), false);
                }
                return Command.SINGLE_SUCCESS;
            }))));

        // /resonic map [radius] [pixels] : a map of everything that shapes the terrain around you
        // (relief, rivers and lakes, and every parameter as an overlay), written to
        // resonic-map.html in the world folder and opened in singleplayer. See MapExport.
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal("map")
                .executes(ctx -> MapExport.run(ctx.getSource(), MapExport.DEFAULT_RADIUS))
                .then(Commands.argument("radius", IntegerArgumentType.integer(256, ParamMap.MAX_RADIUS))
                    .executes(ctx -> MapExport.run(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "radius")))
                    // optional image size (pixels per side); 2600 when left out
                    .then(Commands.argument("pixels", IntegerArgumentType.integer(ParamMap.MIN_PIXELS, ParamMap.MAX_PIXELS))
                        .executes(ctx -> MapExport.run(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "radius"),
                            IntegerArgumentType.getInteger(ctx, "pixels"))))))));

        // /resonic palettes : the biome palettes' categories and their biomes, those that
        // may occur where you stand in green (dev.resonic.world.BiomePalettes).
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("resonic").requires(Resonic::mayUseCommands).then(Commands.literal("palettes")
                .executes(ctx -> dev.resonic.world.PaletteCommand.run(ctx.getSource())))));

        // Automated smoke test: -Dresonic.selfcheck=<radius in chunks>. Checks
        // chunks around the origin once the server is up, logs the result and
        // stops the server. Used by "gradlew runServer -Pselfcheck".
        String selfcheck = System.getProperty("resonic.selfcheck");
        if (selfcheck != null) {
            ServerLifecycleEvents.SERVER_STARTED.register(server -> {
                WorldModel model = ResonicChunkGenerator.modelOf(server.overworld().getChunkSource().randomState());
                if (model == null) {
                    LOGGER.error("Resonic self-check FAILED: the overworld is not generated by Resonic");
                } else {
                    int radius = 40;
                    try { radius = Integer.parseInt(selfcheck); } catch (NumberFormatException ignored) { }
                    // -Dresonic.center=x,z: check around that block instead of the origin.
                    int ccx = 0, ccz = 0;
                    String center = System.getProperty("resonic.center");
                    if (center != null) {
                        String[] xz = center.split(",");
                        ccx = Integer.parseInt(xz[0].trim()) >> 4;
                        ccz = Integer.parseInt(xz[1].trim()) >> 4;
                    }
                    long t0 = System.nanoTime();
                    SelfCheck.Result r = SelfCheck.run(server.overworld(), model, ccx, ccz, radius, 96, true);
                    SelfCheck.log(r);
                    LOGGER.info("Resonic self-check took {} ms", (System.nanoTime() - t0) / 1_000_000);
                    LOGGER.info("Resonic: powder snow tops made snow blocks: {}", dev.resonic.world.ResonicChunkGenerator.POWDER_TOPS.get());
                    LOGGER.info("Resonic: village path patches filled with path: {}", dev.resonic.world.VillageBridges.PATCHES_FILLED.get());
                    LOGGER.info("Resonic: snow and ice taken off steep slopes: {}, snow layer blocks laid there: {}", dev.resonic.world.ResonicChunkGenerator.STEEP_BARED.get(),
                        dev.resonic.world.ResonicChunkGenerator.STEEP_LAYERS.get());
                    logClientCheck();
                    logBoatLiftCheck(server.overworld(), model, ccx, ccz, radius);
                    // -Dresonic.census=<radius in blocks>: biome shares, for tuning WorldModel.climate.
                    String census = System.getProperty("resonic.census");
                    if (census != null) {
                        int blocks = 12288;
                        try { blocks = Integer.parseInt(census); } catch (NumberFormatException ignored) { }
                        for (String line : SelfCheck.census(server.overworld(), model, 0, 0, blocks, 128)) LOGGER.info("{}", line);
                    }
                    // -Dresonic.probe=x,z: a map of the biomes round that block, one letter per
                    // biome (the legend after it), every block 41 x 21, for finding odd strips.
                    String probe = System.getProperty("resonic.probe");
                    if (probe != null) {
                        String[] xz = probe.split(",");
                        int px = Integer.parseInt(xz[0].trim()), pz = Integer.parseInt(xz[1].trim());
                        var lvl = server.overworld();
                        java.util.Map<String, Character> letters = new java.util.LinkedHashMap<>();
                        String abc = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
                        for (int dz = -10; dz <= 10; dz++) {
                            StringBuilder row = new StringBuilder();
                            for (int dx = -20; dx <= 20; dx++) {
                                int x = px + dx, z = pz + dz;
                                lvl.getChunk(x >> 4, z >> 4);
                                int y = lvl.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z);
                                String b = lvl.getBiome(new BlockPos(x, y, z)).unwrapKey().map(k -> k.identifier().getPath()).orElse("?");
                                letters.putIfAbsent(b, abc.charAt(Math.min(letters.size(), abc.length() - 1)));
                                row.append(dx == 0 && dz == 0 ? '+' : letters.get(b));
                            }
                            LOGGER.info("Resonic probe {} {}", String.format("%+3d", dz), row);
                        }
                        StringBuilder legend = new StringBuilder();
                        letters.forEach((k, ch) -> legend.append(ch).append('=').append(k).append(' '));
                        LOGGER.info("Resonic probe legend: {}", legend);
                        // Height profiles through the point, along x and along z: each column's
                        // top (not air or a plant) and what it is: S snow block, s snow layer,
                        // I ice, P powder snow, r stone-like rock, g grass, d dirt, o other.
                        for (int axis = 0; axis < 2; axis++) {
                            StringBuilder hs = new StringBuilder(), ts = new StringBuilder(), ls = new StringBuilder();
                            for (int d = -12; d <= 12; d++) {
                                int x = axis == 0 ? px + d : px, z = axis == 0 ? pz : pz + d;
                                lvl.getChunk(x >> 4, z >> 4);
                                int y = lvl.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                                // A snow layer on top need not block motion (the heightmap misses it): look one up.
                                if (lvl.getBlockState(new BlockPos(x, y + 1, z)).is(net.minecraft.world.level.block.Blocks.SNOW)) y++;
                                var st = lvl.getBlockState(new BlockPos(x, y, z));
                                char tc = st.is(net.minecraft.world.level.block.Blocks.SNOW_BLOCK) ? 'S' : st.is(net.minecraft.world.level.block.Blocks.SNOW) ? 's'
                                    : st.is(net.minecraft.world.level.block.Blocks.POWDER_SNOW) ? 'P' : st.getBlock().getDescriptionId().contains("ice") ? 'I'
                                    : st.is(net.minecraft.tags.BlockTags.BASE_STONE_OVERWORLD) ? 'r' : st.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK) ? 'g'
                                    : st.is(net.minecraft.tags.BlockTags.DIRT) ? 'd' : 'o';
                                hs.append(String.format("%4d", y));
                                ts.append("   ").append(tc);
                                ls.append(String.format("%4d", st.is(net.minecraft.world.level.block.Blocks.SNOW)
                                    ? st.getValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS) : 0));
                            }
                            LOGGER.info("Resonic probe {} heights {}", axis == 0 ? "x" : "z", hs);
                            LOGGER.info("Resonic probe {} tops    {}", axis == 0 ? "x" : "z", ts);
                            LOGGER.info("Resonic probe {} layers  {}", axis == 0 ? "x" : "z", ls);
                        }
                        WorldModel.ClimateSample cs = model.climate(px, pz);
                        LOGGER.info("Resonic probe at {} {}: continentalness {} erosion {}", px, pz, cs.continentalness, cs.erosion);
                    }
                    // -Dresonic.valley=x,z: what /resonic valley says there (and its map), as a test of the command.
                    String valley = System.getProperty("resonic.valley");
                    if (valley != null) {
                        String[] xz = valley.split(",");
                        int vx = Integer.parseInt(xz[0].trim()), vz = Integer.parseInt(xz[1].trim());
                        for (Component line : ValleyInfo.describe(model, vx, vz)) LOGGER.info("{}", line.getString());
                        for (Component line : ValleyInfo.map(model, vx, vz)) LOGGER.info("{}", line.getString());
                    }
                    // -Dresonic.villagesim: also write the layout page of the village nearest the centre (as /resonic villagesim).
                    if (System.getProperty("resonic.villagesim") != null) {
                        net.minecraft.core.BlockPos from = new net.minecraft.core.BlockPos((ccx << 4) + 8, 0, (ccz << 4) + 8);
                        // The nearest village found as /locate finds it (within 50 squares), its chunk loaded, so a
                        // centre need not be right on one.
                        net.minecraft.core.BlockPos found = server.overworld().findNearestMapStructure(net.minecraft.tags.StructureTags.VILLAGE, from, 50, false);
                        if (found != null) {
                            server.overworld().getChunk(found.getX() >> 4, found.getZ() >> 4);
                            LOGGER.info("Resonic village simulation: nearest village at {} {}", found.getX(), found.getZ());
                            from = found;
                        }
                        Object sim = dev.resonic.world.VillageSim.simulate(server.overworld(), from);
                        LOGGER.info("Resonic village simulation: {}", sim);
                    }
                    // -Dresonic.borderstats=border,samples[,range[,seed[,biome step]]][,vanilla]: surface biomes, structures, volcanoes,
                    // impact craters and deltas inside borders of that size, a seed each (BorderStatsRun).
                    String borderStats = System.getProperty("resonic.borderstats");
                    if (borderStats != null) {
                        try {
                            // the word "vanilla" anywhere in the list: the same samples on vanilla's default overworld
                            java.util.List<String> all = java.util.Arrays.stream(borderStats.split(",")).map(String::trim).toList();
                            boolean vanilla = all.stream().anyMatch(s -> s.equalsIgnoreCase("vanilla"));
                            String[] p = all.stream().filter(s -> !s.equalsIgnoreCase("vanilla")).toArray(String[]::new);
                            int range = p.length > 2 ? Integer.parseInt(p[2]) : 0;
                            long base = p.length > 3 ? Long.parseLong(p[3]) : 1;
                            int step = p.length > 4 ? Integer.parseInt(p[4]) : dev.resonic.world.BorderStatsRun.DEFAULT_STEP;
                            dev.resonic.world.BorderStatsRun.run(server.overworld(), Integer.parseInt(p[0]), Integer.parseInt(p[1]), range, base, step, vanilla,
                                line -> LOGGER.info("{}", line));
                        } catch (Exception e) {
                            LOGGER.error("Resonic border stats failed", e);
                        }
                    }
                    // -Dresonic.map=<radius>: also write the terrain map (as /resonic map) around the centre.
                    String map = System.getProperty("resonic.map");
                    if (map != null) {
                        try {
                            long m0 = System.nanoTime();
                            var out = MapExport.write(server.overworld(), model, (ccx << 4) + 8, (ccz << 4) + 8, Integer.parseInt(map.trim()));
                            LOGGER.info("Resonic map written in {} ms: {}", (System.nanoTime() - m0) / 1_000_000, out);
                        } catch (Exception e) {
                            LOGGER.error("Resonic map failed", e);
                        }
                    }
                }
                server.halt(false);
            });
        }

        LOGGER.info("Resonic initialised");
    }

    private static int valley(CommandSourceStack source, int x, int z, boolean map) {
        WorldModel model = ResonicChunkGenerator.modelOf(source.getLevel().getChunkSource().randomState());
        if (model == null) {
            source.sendFailure(Component.literal("This dimension is not generated by Resonic."));
            return 0;
        }
        for (Component line : map ? ValleyInfo.map(model, x, z) : ValleyInfo.describe(model, x, z)) {
            source.sendSuccess(() -> line, false);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static String flagNames(int f) {
        StringBuilder sb = new StringBuilder();
        if ((f & ColumnPatch.RIVER) != 0) sb.append("river ");
        if ((f & ColumnPatch.LAKE) != 0) sb.append("lake ");
        if ((f & ColumnPatch.OCEAN) != 0) sb.append("ocean ");
        if ((f & ColumnPatch.ROCK) != 0) sb.append("rock ");
        if ((f & ColumnPatch.SEALED) != 0) sb.append("sealed ");
        return sb.length() == 0 ? "-" : sb.toString().trim();
    }

    /**
     * Self-check: can a player join without the mod (the user, 2026-11-22: "I
     * dont want players to have to download it")? Fabric API turns a client
     * away only when, at login, it has entries of mods in registries it syncs
     * (blocks, items, entity types ...): its RegistrySyncManager then has a
     * map to send, and a client without Fabric cannot take it. Resonic only
     * adds a chunk generator, a biome source and density function types,
     * which are stored by name and never sent; the dimension types and world
     * presets are data, which vanilla sends to any client; its commands use
     * only vanilla argument types. This asks Fabric for the map it would send
     * (internal API, by reflection: a tool, not used in play) and logs
     * whether a client without the mod can join.
     */
    /**
     * Self-check of BoatLift: every river step of 1 to 2 blocks in the checked
     * chunks (a river column whose water stands 1-2 above a river neighbour's,
     * at most BOAT_TESTS of them): a boat on the lower water, facing the
     * step, climbs with stepTarget as if forward were held; it must reach the
     * upper water's surface.
     */
    private static void logBoatLiftCheck(net.minecraft.server.level.ServerLevel level, WorldModel model, int ccx, int ccz, int radius) {
        int steps = 0, lifted = 0, wrong = 0;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        outer:
        for (int cz = ccz - radius; cz <= ccz + radius; cz++) {
            for (int cx = ccx - radius; cx <= ccx + radius; cx++) {
                ColumnPatch p = model.chunk(cx, cz);
                for (int k = 0; k < 256; k++) {
                    if ((p.flags[k] & ColumnPatch.RIVER) == 0 || !p.hasWater(k)) continue;
                    int x = (cx << 4) + (k & 15), z = (cz << 4) + (k >> 4), wy = p.waterY[k];
                    for (int[] d : dirs) {
                        int nx = x + d[0], nz = z + d[1];
                        ColumnPatch q = model.chunk(nx >> 4, nz >> 4);
                        int kq = ((nz & 15) << 4) | (nx & 15);
                        if ((q.flags[kq] & ColumnPatch.RIVER) == 0 || !q.hasWater(kq)) continue;
                        int rise = q.waterY[kq] - wy;
                        if (rise < 1 || rise > dev.resonic.world.BoatLift.MAX_RISE) continue;
                        if (!level.getFluidState(new net.minecraft.core.BlockPos(x, wy, z)).is(net.minecraft.tags.FluidTags.WATER)) continue;
                        var boat = net.minecraft.world.entity.EntityType.OAK_BOAT.create(level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
                        if (boat == null) continue;
                        boat.setYRot((float) Math.toDegrees(Math.atan2(-d[0], d[1])));
                        boat.setPos(x + 0.5 - 0.3 * d[0], wy + 0.9, z + 0.5 - 0.3 * d[1]);
                        steps++;
                        // Forward held: climb steps until none is left (at most BOAT_CLIMB).
                        double s0 = surfaceUnder(level, boat), sMax = s0;
                        int moves = 0;
                        for (; moves < BOAT_CLIMB; moves++) {
                            net.minecraft.world.phys.Vec3 to = dev.resonic.world.BoatLift.stepTarget(level, boat);
                            if (to == null) break;
                            boat.setPos(to.x, to.y, to.z);
                            sMax = Math.max(sMax, surfaceUnder(level, boat));
                        }
                        if (moves > 0) lifted++;
                        // Wrong: it moved but never reached the upper water (within 0.2 of a block).
                        if (moves > 0 && sMax - s0 < rise - 0.2) {
                            wrong++;
                            if (wrong <= 4 && Boolean.getBoolean("resonic.boatdebug")) {
                                double yaw = Math.toRadians(boat.getYRot()), fx = -Math.sin(yaw), fz = Math.cos(yaw);
                                StringBuilder sb = new StringBuilder();
                                for (double dd = 0; dd <= 6; dd += 0.5) {
                                    sb.append(String.format(" %.1f", dev.resonic.world.BoatLift.surfaceAt(level, boat.getX() + fx * dd, boat.getZ() + fz * dd,
                                        net.minecraft.util.Mth.floor(boat.getY()) + 3, 6) - wy));
                                }
                                boolean free = level.noCollision(boat, boat.getBoundingBox().move(fx * 0.5, 0.2, fz * 0.5));
                                LOGGER.info("boat stuck at {} {} after {} moves (rise {}), surfaces ahead:{}; box free ahead {}",
                                    String.format("%.1f", boat.getX()), String.format("%.1f", boat.getZ()), moves, rise, sb, free);
                            }
                        }
                        if (steps >= BOAT_TESTS) break outer;
                    }
                }
            }
        }
        LOGGER.info("Resonic boat lift check: {} river steps of 1-{} blocks tried, {} climbed ({} stopped short of the upper water)",
            steps, dev.resonic.world.BoatLift.MAX_RISE, lifted, wrong);
    }

    private static final int BOAT_TESTS = 300, BOAT_CLIMB = 40;

    /** The water surface height under a boat (BoatLift.surfaceAt), or NaN. */
    private static double surfaceUnder(net.minecraft.server.level.ServerLevel level, net.minecraft.world.entity.Entity boat) {
        return dev.resonic.world.BoatLift.surfaceAt(level, boat.getX(), boat.getZ(), net.minecraft.util.Mth.floor(boat.getY()) + 1, 3);
    }

    private static void logClientCheck() {
        try {
            Class<?> c = Class.forName("net.fabricmc.fabric.impl.registry.sync.RegistrySyncManager");
            java.lang.reflect.Method m = c.getMethod("createAndPopulateRegistryMap");
            Object map = m.invoke(null);
            if (map == null || ((java.util.Map<?, ?>) map).isEmpty()) {
                LOGGER.info("Resonic client check PASSED: no modded synced registries, players can join without the mod");
            } else {
                LOGGER.warn("Resonic client check FAILED: these registries would need the mod on the client: {}", ((java.util.Map<?, ?>) map).keySet());
            }
        } catch (Throwable e) {
            LOGGER.warn("Resonic client check could not run: {}", e.toString());
        }
    }
}
