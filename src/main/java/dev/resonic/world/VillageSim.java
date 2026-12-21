package dev.resonic.world;

import core.terrain.WorldModel;
import dev.resonic.Resonic;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.storage.LevelResource;

/**
 * /resonic villagesim: the nearest village laid out again, step by step, as a
 * page (the user, 2026-11-27: "a visualizer through simulation would be good
 * so I can see how it would happen step by step"). The village's layout is
 * run once more exactly as the world ran it (same seed, same place), with a
 * Recorder watching VillageJigsaw: every piece placed, every piece refused for
 * the water, every river reached and what the bridge checks said. The page
 * shows the land round it (water, the 2-block band where nothing may stand,
 * and each side of the water in its own colour) and plays the steps.
 */
public final class VillageSim {
    private VillageSim() {}

    private static final ThreadLocal<Recorder> CURRENT = new ThreadLocal<>();

    /** The recorder watching this thread's layout, or null (almost always). */
    static Recorder recorder() {
        return CURRENT.get();
    }

    /** What a layout did, in order. */
    public static final class Recorder {
        VillageJigsaw.Village village;
        final List<String> events = new ArrayList<>();
        int refused;
        /** Set when the layout laid here is not the village in the world (simulate). */
        String mismatch;
        static final int MAX_EVENTS = 20000;   // was 6000: with buildings that find no room recorded, a plains village reached 5661

        void start(VillageJigsaw.Village v) {
            if (village == null) village = v;
        }

        private void add(String type, String kind, int x0, int z0, int x1, int z1, String msg) {
            add(type, kind, x0, z0, x1, z1, msg, "");
        }

        private void add(String type, String kind, int x0, int z0, int x1, int z1, String msg, String extra) {
            if (events.size() >= MAX_EVENTS) return;
            events.add(String.format(Locale.ROOT, "{\"t\":\"%s\",\"k\":\"%s\",\"b\":[%d,%d,%d,%d],\"m\":%s%s}", type, kind, x0, z0, x1, z1, quote(msg), extra));
        }

        /**
         * A cost as the page reads it: [depth, depth cost, rise per block, slope cost, water blocks, water cost,
         * buildings placed, building cost, total, steep]; water blocks -1 for "no water near".
         */
        private static String costJson(VillageJigsaw.Cost c) {
            return String.format(Locale.ROOT, "[%d,%.1f,%.2f,%.1f,%d,%.1f,%d,%.1f,%.1f,%d]",
                c.foot(), c.foot() / VillageJigsaw.FOOT_PER, c.gradient(), VillageJigsaw.SLOPE_W * c.gradient(),
                c.waterDist() >= VillageJigsaw.NO_WATER_NEAR ? -1 : c.waterDist(), c.waterCost(),
                c.buildings(), VillageJigsaw.BUILDING_W * c.buildings(), c.total(), c.steep() ? 1 : 0);
        }

        void piece(BoundingBox b, String kind, String what) {
            add("piece", kind, b.minX(), b.minZ(), b.maxX(), b.maxZ(), kind + ": " + shortName(what));
        }

        void refused(BoundingBox b, String kind, String why) {
            refused++;
            add("refused", kind, b.minX(), b.minZ(), b.maxX(), b.maxZ(), kind + " refused: " + why);
        }

        /** A piece taken out after the layout (VillageJigsaw.finish: dead-end streets). */
        void pruned(BoundingBox b, String why) {
            add("prune", "street", b.minX(), b.minZ(), b.maxX(), b.maxZ(), why);
        }

        /** A growth-order decision about a waiting piece: "grow" or "drop" (VillageJigsaw.turn). */
        void node(String type, BoundingBox b, String msg, VillageJigsaw.Cost now, List<Object[]> rivals, String name) {
            String c = costJson(now);
            StringBuilder x = new StringBuilder(",\"n\":").append(quote(label(name)))
                .append(",\"c\":").append(c).append(",\"qc\":").append(c).append(",\"o\":[");
            for (int k = 0; k < rivals.size(); k++) {
                BoundingBox r = (BoundingBox) rivals.get(k)[0];
                x.append(k > 0 ? "," : "").append(String.format(Locale.ROOT, "{\"b\":[%d,%d,%d,%d],\"c\":%s,\"n\":%s}",
                    r.minX(), r.minZ(), r.maxX(), r.maxZ(), costJson((VillageJigsaw.Cost) rivals.get(k)[1]), quote(label((String) rivals.get(k)[2]))));
            }
            add(type, "node", b.minX(), b.minZ(), b.maxX(), b.maxZ(), msg, x.append("]").toString());
        }

        void bridge(BoundingBox b, String what) {
            add("bridge", "bridge", b.minX(), b.minZ(), b.maxX(), b.maxZ(), what);
        }

        void bridge(BoundingBox b, String what, VillageJigsaw.Worth w) {
            add("bridge", "bridge", b.minX(), b.minZ(), b.maxX(), b.maxZ(), what, worthJson(w));
        }

        /** A bridge turned down on what it would save (VillageJigsaw.bridgeWorth); `msg` complete. */
        void noBridge(BlockPos at, BlockPos water, String msg, VillageJigsaw.Worth w) {
            add("nobridge", "river", Math.min(at.getX(), water.getX()) - 1, Math.min(at.getZ(), water.getZ()) - 1,
                Math.max(at.getX(), water.getX()) + 1, Math.max(at.getZ(), water.getZ()) + 1, msg, worthJson(w));
        }

        /** The landing and the pair of places whose walk the bridge shortens most, for the map: x, pa, pb, db/da (-1: no way on foot). */
        private static String worthJson(VillageJigsaw.Worth w) {
            StringBuilder s = new StringBuilder(String.format(Locale.ROOT, ",\"x\":[%d,%d]", w.x().getX(), w.x().getZ()));
            if (w.a() != null && w.b() != null) s.append(String.format(Locale.ROOT, ",\"pa\":[%d,%d,%d,%d],\"pb\":[%d,%d,%d,%d],\"db\":%d,\"da\":%d",
                w.a().minX(), w.a().minZ(), w.a().maxX(), w.a().maxZ(), w.b().minX(), w.b().minZ(), w.b().maxX(), w.b().maxZ(),
                w.before() == Integer.MAX_VALUE ? -1 : w.before(), w.after() == Integer.MAX_VALUE ? -1 : w.after()));
            // The way that walk took before the bridge (VillageJigsaw.route): the points it turns at.
            if (w.old() != null && !w.old().isEmpty()) {
                s.append(",\"old\":[");
                for (int k = 0; k < w.old().size(); k++)
                    s.append(k > 0 ? "," : "").append('[').append(w.old().get(k).getX()).append(',').append(w.old().get(k).getZ()).append(']');
                s.append(']');
            }
            return s.toString();
        }

        void noBridge(BlockPos at, BlockPos landing, String why) {
            // From the street's end to the far landing, 3 wide: where the bridge would have been.
            add("nobridge", "river", Math.min(at.getX(), landing.getX()) - 1, Math.min(at.getZ(), landing.getZ()) - 1,
                Math.max(at.getX(), landing.getX()) + 1, Math.max(at.getZ(), landing.getZ()) + 1, "river reached, no bridge: " + why);
        }
    }

    /** "kind: element" with the element's long form shortened ("street: village/plains/streets/straight_02"). */
    private static String label(String kindAndElement) {
        int c = kindAndElement.indexOf(": ");
        return c < 0 ? shortName(kindAndElement) : kindAndElement.substring(0, c + 2) + shortName(kindAndElement.substring(c + 2));
    }

    private static String shortName(String element) {
        int i = element.indexOf("village/");
        if (i < 0) return element;
        int j = element.indexOf(']', i);
        return element.substring(i, j < 0 ? element.length() : j);
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** The command: the village nearest the source (its start in a loaded chunk within 16 chunks), laid out again and written as a page. */
    public static int run(CommandSourceStack source) {
        ServerLevel level = source.getLevel();
        Object r = simulate(level, BlockPos.containing(source.getPosition()));
        if (r instanceof String err) {
            source.sendFailure(Component.literal(err));
            return 0;
        }
        String path = r.toString();
        boolean open = !level.getServer().isDedicatedServer();
        source.sendSuccess(() -> Component.literal("Village layout written: ")
            .append(Component.literal(path).withStyle(s -> s.withUnderlined(true).withColor(ChatFormatting.AQUA)
                .withClickEvent(new ClickEvent.CopyToClipboard(path)))), false);
        if (open) Util.getPlatform().openPath((Path) r);
        return 1;
    }

    /** Lays out the village nearest p again with a recorder and writes the page: its Path, or an error message (String). */
    public static Object simulate(ServerLevel level, BlockPos p) {
        WorldModel model = ResonicChunkGenerator.modelOf(level.getChunkSource().randomState());
        if (model == null || !model.settings.villageBridges) return "Village layout round rivers is only in new Resonic worlds.";
        var structures = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        StructureStart best = null;
        double bestD = Double.MAX_VALUE;
        for (int dz = -16; dz <= 16; dz++) for (int dx = -16; dx <= 16; dx++) {
            LevelChunk c = level.getChunkSource().getChunkNow((p.getX() >> 4) + dx, (p.getZ() >> 4) + dz);
            if (c == null) continue;
            for (var e : c.getAllStarts().entrySet()) {
                var id = structures.getKey(e.getKey());
                if (id == null || !id.getPath().startsWith("village") || !e.getValue().isValid()) continue;
                BlockPos m = e.getValue().getBoundingBox().getCenter();
                double d = Math.hypot(m.getX() - p.getX(), m.getZ() - p.getZ());
                if (d < bestD) { bestD = d; best = e.getValue(); }
            }
        }
        if (best == null) return "No village start within 16 chunks (loaded). Go nearer to one.";
        Structure structure = best.getStructure();
        Holder<Structure> holder = structures.wrapAsHolder(structure);
        ChunkPos at = best.getChunkPos();
        Recorder rec = new Recorder();
        CURRENT.set(rec);
        StructureStart again;
        try {
            var gen = level.getChunkSource().getGenerator();
            // The structure's own biomes, as the game checks them (ChunkGenerator): with
            // every biome let through (b -> true, as first written) the town centre's
            // place (VillageJigsaw.startPlace, which asks the biome) could differ from
            // the game's, and the whole village with it (the user, 2026-11-27: a desert
            // village that "doesn't look anything like its villagesim version").
            again = structure.generate(holder, level.dimension(), level.registryAccess(), gen, gen.getBiomeSource(), level.getChunkSource().randomState(),
                level.getStructureManager(), level.getSeed(), at, 0, level, structure.biomes()::contains);
        } finally {
            CURRENT.remove();
        }
        if (rec.village == null) return "That village's layout did not run through the river rules.";
        // Step 1: how this spot came to have a village (VillageSites.explain), the start chunk outlined.
        List<String> why = VillageSites.explain(level.getChunkSource().getGeneratorState(), at);
        if (why != null) rec.events.add(0, String.format(Locale.ROOT, "{\"t\":\"site\",\"k\":\"site\",\"b\":[%d,%d,%d,%d],\"m\":%s,\"w\":[%s]}",
            at.getMinBlockX(), at.getMinBlockZ(), at.getMaxBlockX(), at.getMaxBlockZ(), quote("Where the village goes: " + why.get(why.size() - 1)),
            String.join(",", why.stream().map(VillageSim::quote).toList())));
        // Does the layout match the village in the world? Not when the world's was
        // laid out by another build of Resonic (it is saved with the chunks).
        Set<String> inWorld = new HashSet<>(), laid = new HashSet<>();
        for (var pc : best.getPieces()) inWorld.add(pc.getBoundingBox().toString());
        for (var pc : again.getPieces()) laid.add(pc.getBoundingBox().toString());
        int match = 0;
        for (String s : laid) if (inWorld.contains(s)) match++;
        rec.mismatch = match == laid.size() && laid.size() == inWorld.size() ? null
            : "Not the village in the world: " + match + " of its " + inWorld.size() + " pieces are laid the same here. The world's was most likely laid out by an older build of Resonic (a village is saved when its chunks are made); new land gets this layout.";
        Path out = level.getServer().getWorldPath(LevelResource.ROOT).resolve("resonic-village.html").toAbsolutePath().normalize();
        try {
            Files.writeString(out, page(model, rec, structures.getKey(structure).getPath(), at, again.getPieces().size()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            Resonic.LOGGER.error("Village simulation page failed", e);
            return "Could not write the page: " + e;
        }
        Resonic.LOGGER.info("Resonic village layout: {} steps, {} bridges allowed, page {}", rec.events.size(), rec.village.maxBridges(), out);
        Resonic.LOGGER.info("Resonic village layout: {}", rec.mismatch == null ? "same as the village in the world" : rec.mismatch);
        return out;
    }

    /** The page: the land as a grid (0 water, 1 the no-build band, 2+ sides), the steps, and a player for them. */
    private static String page(WorldModel model, Recorder rec, String name, ChunkPos at, int pieces) {
        VillageJigsaw.Sides s = rec.village.sides;
        int w = s.w;
        byte[] grid = new byte[w * w];
        for (int j = 0; j < w; j++) for (int i = 0; i < w; i++) {
            int id = s.id[j * w + i];
            if (id < 0) { grid[j * w + i] = 0; continue; }
            boolean band = false;
            for (int dj = -VillageJigsaw.NO_WATER; dj <= VillageJigsaw.NO_WATER && !band; dj++)
                for (int di = -VillageJigsaw.NO_WATER; di <= VillageJigsaw.NO_WATER && !band; di++) {
                    int ii = i + di, jj = j + dj;
                    band = ii >= 0 && jj >= 0 && ii < w && jj < w && s.id[jj * w + ii] < 0;
                }
            grid[j * w + i] = (byte) (band ? 1 : 2 + id % 200);
        }
        // Ground heights, for the faint slope shading (the user, 2026-11-27:
        // "add a heightmap to the visualization, very subtle, just so people
        // can see the slopes"): one 16-bit height per column, little-endian.
        byte[] hm = new byte[w * w * 2];
        for (int j = 0; j < w; j++) for (int i = 0; i < w; i++) {
            int x = s.x0 + i, z = s.z0 + j;
            core.rivers.ColumnPatch p = model.chunk(x >> 4, z >> 4);
            int h = p.groundY[p.index(x, z)], k = (j * w + i) * 2;
            hm[k] = (byte) h;
            hm[k + 1] = (byte) (h >> 8);
        }
        StringBuilder js = new StringBuilder();
        js.append(String.format(Locale.ROOT, "const D={name:%s,mismatch:%s,x0:%d,z0:%d,w:%d,bridges:%d,refused:%d,pieces:%d,grid:\"%s\",hm:\"%s\",ev:[",
            quote(name + " at chunk " + at.x + " " + at.z), rec.mismatch == null ? "null" : quote(rec.mismatch), s.x0, s.z0, w, rec.village.maxBridges(), rec.refused, pieces,
            Base64.getEncoder().encodeToString(grid), Base64.getEncoder().encodeToString(hm)));
        for (int k = 0; k < rec.events.size(); k++) js.append(k > 0 ? "," : "").append(rec.events.get(k));
        js.append("]};");
        return PAGE.replace("/*DATA*/", js.toString());
    }

    private static final String PAGE = """
        <!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>Village Layout</title>
        <style>
        :root{--bg:#f6f5f1;--fg:#1d1d1b;--mut:#6b6a64;--line:#d9d7cf;--panel:#fff}
        @media (prefers-color-scheme:dark){:root{--bg:#161614;--fg:#ecebe6;--mut:#9a988f;--line:#34332e;--panel:#1f1f1c}}
        body{margin:0;background:var(--bg);color:var(--fg);font:14px/1.45 system-ui,sans-serif}
        main{max-width:1200px;margin:0 auto;padding:16px;display:grid;grid-template-columns:minmax(0,1fr) 340px;gap:16px}
        @media (max-width:860px){main{grid-template-columns:1fr}}
        canvas{width:100%;height:auto;image-rendering:pixelated;border:1px solid var(--line);border-radius:6px;background:#000}
        .panel{background:var(--panel);border:1px solid var(--line);border-radius:6px;padding:12px}
        h1{font-size:17px;margin:0 0 4px}.mut{color:var(--mut)}
        .row{display:flex;gap:8px;align-items:center;margin:8px 0}input[type=range]{flex:1}
        button{font:inherit;padding:4px 10px;border:1px solid var(--line);border-radius:4px;background:var(--bg);color:var(--fg);cursor:pointer}
        #log{max-height:52vh;overflow:auto;font-size:12px}#log div{padding:2px 4px;border-radius:3px}#log .cur{background:#f2c94c55}
        .sw{display:inline-block;width:10px;height:10px;border-radius:2px;margin-right:4px;vertical-align:-1px}
        .ct{width:100%;border-collapse:collapse;font-size:12px}.ct td{padding:2px 4px}.num{text-align:right;font-variant-numeric:tabular-nums}
        .tot td{border-top:1px solid var(--line);font-weight:600}.h2{font-weight:600;margin:10px 0 4px;font-size:12px}
        .rv .r{display:grid;grid-template-columns:34px 1fr 74px;gap:6px;align-items:center;font-size:12px;padding:1px 2px;border-radius:3px;cursor:default}
        .rv .r:hover{background:#4cc9f033}.rv .me{font-weight:600}
        .sb{display:flex;height:10px;background:var(--line);border-radius:2px;overflow:hidden}.sb i{display:block;height:100%}
        .note{font-size:12px;margin-top:4px}
        .l2{height:2.9em;overflow:hidden;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow-wrap:anywhere}
        .l3{height:4.35em;overflow:hidden;display:-webkit-box;-webkit-line-clamp:3;-webkit-box-orient:vertical;overflow-wrap:anywhere}
        .whyh{height:1.6em;margin-top:12px;font-size:13px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
        #log.hideref .rf{display:none}#log.hidenb .nb{display:none}
        #tip{position:fixed;display:none;pointer-events:none;z-index:9;max-width:360px;background:var(--panel);color:var(--fg);border:1px solid var(--line);
          border-left:4px solid #4cc9f0;border-radius:6px;padding:6px 9px;font-size:12px;box-shadow:0 4px 14px #0004;overflow-wrap:anywhere}
        canvas{cursor:crosshair}
        </style></head><body><main>
        <div><canvas id="c"></canvas></div>
        <div class="panel"><h1 id="t"></h1><div class="mut" id="sum"></div>
        <div class="row"><button id="play">Play</button><button id="back">&#9664;</button><button id="fwd">&#9654;</button>
        <input id="step" type="range" min="0" value="0"><span id="n"></span></div>
        <div class="row"><label><input id="hideref" type="checkbox" checked> hide refused steps</label>
        <label><input id="hidenb" type="checkbox" checked> hide failed bridges</label>
        <label><input id="hidelog" type="checkbox" checked> hide the step list</label>
        <label><input id="slopes" type="checkbox" checked> show slopes</label></div>
        <div class="row"><label><input id="ref" type="checkbox"> show refused pieces</label>
        <label>speed <select id="spd"><option value="250">slow</option><option value="80" selected>normal</option><option value="15">fast</option></select></label></div>
        <div class="mut" style="font-size:12px;margin:6px 0">
        <span class="sw" style="background:#2f6fd6"></span>water <span class="sw" style="background:#8fb3e6"></span>no-build band (2 blocks)
        <span class="sw" style="background:#7da45a"></span>sides (one colour each) <span class="sw" style="background:#c9c2b0"></span>street
        <span class="sw" style="background:#a0522d"></span>building <span class="sw" style="background:#e8a33d"></span>bridge
        <span class="sw" style="border:2px solid #e5484d;width:7px;height:7px"></span>refused / no bridge
        <span class="sw" style="border:2px solid #9b5de5;width:7px;height:7px"></span>steep, not grown
        <span class="sw" style="border:2px dashed #ffe14d;width:7px;height:7px"></span>growing from
        <span class="sw" style="border:2px solid #4cc9f0;width:7px;height:7px"></span>other spots waiting (numbered by place in line)
        <br>At a bridge step: <b>X</b> its landing, <span class="sw" style="border:2px solid #ff4fd8;width:7px;height:7px"></span>the two buildings
        (or X) whose walk on foot it shortens most (built if the wasted walk between them, on foot less in a straight line, drops by 150+); <b style="color:#ffa31a">orange</b>: their old way on foot, before the bridge</div>
        <div class="mut note" id="hleg"></div>
        <div class="mut note">The village always grows next from the waiting spot with the lowest cost. A spot's cost is worked out when it joins the line and checked again when its turn comes.</div>
        <div id="cur" style="min-height:3em;margin-top:8px"></div><div id="logwrap"><div class="h2">All steps</div><div id="log" style="max-height:34vh"></div></div></div>
        </main><script>
        /*DATA*/
        const cv=document.getElementById('c'),g=cv.getContext('2d'),S=3,W=D.w;cv.width=W*S;cv.height=W*S;
        const raw=atob(D.grid),grid=new Uint8Array(raw.length);for(let i=0;i<raw.length;i++)grid[i]=raw.charCodeAt(i);
        const base=document.createElement('canvas');base.width=W;base.height=W;const bg=base.getContext('2d'),im=bg.createImageData(W,W);
        function sideCol(k){const h=(k*137.5)%360;return hsl(h,0.35,0.48);}
        function hsl(h,s,l){const a=s*Math.min(l,1-l),f=n=>{const k=(n+h/30)%12;return Math.round(255*(l-a*Math.max(-1,Math.min(k-3,9-k,1))));};return[f(0),f(8),f(4)];}
        // Ground heights (16-bit, little-endian). Land is drawn darker low and lighter high (from 0.7x at the
        // lowest land in view to 1.25x at the highest), shaded by slope (light from the north-west), with a
        // line every 8 blocks of height and a darker one every 32 (the user: "the terrain height isnt making
        // it clear enough, u dont know what is high and what is low"; a slope shading alone came first).
        const hr=D.hm?atob(D.hm):null,H=new Int16Array(W*W);if(hr)for(let i=0;i<W*W;i++)H[i]=hr.charCodeAt(2*i)|(hr.charCodeAt(2*i+1)<<8);
        function hAt(i,j){i=Math.max(0,Math.min(W-1,i));j=Math.max(0,Math.min(W-1,j));return H[j*W+i];}
        let HLO=1e9,HHI=-1e9;if(hr)for(let i=0;i<W*W;i++)if(grid[i]!=0){HLO=Math.min(HLO,H[i]);HHI=Math.max(HHI,H[i]);}
        if(HHI<=HLO)HHI=HLO+1;
        function buildBase(shade){for(let j=0;j<W;j++)for(let i=0;i<W;i++){const k=j*W+i,v=grid[k];
            let c=v==0?[47,111,214]:v==1?[143,179,230]:sideCol(v-2);
            if(shade&&hr&&v!=0){const dx=hAt(i+1,j)-hAt(i-1,j),dz=hAt(i,j+1)-hAt(i,j-1);
              let f=(0.7+0.55*(H[k]-HLO)/(HHI-HLO))*(1+Math.max(-0.12,Math.min(0.12,-(dx+dz)*0.03)));
              const b8=Math.floor(H[k]/8),r=hAt(i+1,j),d=hAt(i,j+1);
              if(Math.floor(H[k]/32)!=Math.floor(r/32)||Math.floor(H[k]/32)!=Math.floor(d/32))f*=0.75;
              else if(b8!=Math.floor(r/8)||b8!=Math.floor(d/8))f*=0.9;
              c=c.map(x=>Math.max(0,Math.min(255,Math.round(x*f))));}
            im.data.set([c[0],c[1],c[2],255],k*4);}
          bg.putImageData(im,0,0);}
        buildBase(true);
        if(hr)document.getElementById('hleg').innerHTML='Height: <span style="display:inline-block;width:90px;height:9px;vertical-align:-1px;border-radius:2px;'
          +'background:linear-gradient(90deg,rgb(80,80,80),rgb(230,230,230))"></span> low y '+HLO+' to high y '+HHI
          +'; thin lines every 8 blocks, darker every 32. Hover the map for the height there.';
        const col={street:'#c9c2b0',building:'#a0522d',bridge:'#e8a33d'};
        const step=document.getElementById('step'),n=document.getElementById('n'),log=document.getElementById('log');
        step.max=D.ev.length;document.getElementById('t').textContent='Village layout: '+D.name;
        document.getElementById('sum').textContent=D.pieces+' pieces placed, '+D.bridges+' bridges allowed, '+D.refused+' pieces refused (water within 2 blocks, or no room), '+D.ev.length+' steps';
        if(D.mismatch)document.getElementById('sum').insertAdjacentHTML('afterend','<div style="color:#d33;font-weight:600;margin:4px 0">'+D.mismatch+'</div>');
        D.ev.forEach((e,i)=>{const d=document.createElement('div');d.textContent=(i+1)+'. '+e.m;if(e.k=='node')d.style.color=e.t=='grow'?'var(--mut)':'#9b5de5';if(e.t=='refused')d.classList.add('rf');if(e.t=='nobridge')d.classList.add('nb');d.onclick=()=>{step.value=i+1;draw();};log.appendChild(d);});
        // "hide refused steps" (on by default): refused pieces leave the list, and play and the arrows skip them.
        const hideRef=document.getElementById('hideref');
        // "hide the step list" (on by default): the list's scrolling to the current step made the page jitter.
        const hideLog=document.getElementById('hidelog'),logWrap=document.getElementById('logwrap');
        function applyLog(){logWrap.style.display=hideLog.checked?'none':'';}
        hideLog.onchange=()=>{applyLog();draw();};applyLog();
        document.getElementById('slopes').onchange=e=>{buildBase(e.target.checked);draw();};
        // "hide failed bridges" (on by default): rivers reached with no bridge leave the list and the map, and play skips them.
        const hideNb=document.getElementById('hidenb');
        function applyHide(){log.classList.toggle('hideref',hideRef.checked);log.classList.toggle('hidenb',hideNb.checked);}
        hideNb.onchange=()=>{applyHide();draw();};
        function skipped(e){return (hideRef.checked&&e.t=='refused')||(hideNb.checked&&e.t=='nobridge');}
        function move(k,dir){do{k+=dir;}while(k>0&&k<D.ev.length&&skipped(D.ev[k-1]));return Math.max(0,Math.min(D.ev.length,k));}
        hideRef.onchange=()=>{applyHide();draw();};applyHide();
        function rect(e,fill,stroke){const[x0,z0,x1,z1]=e.b;const x=(x0-D.x0)*S,y=(z0-D.z0)*S,w=(x1-x0+1)*S,h=(z1-z0+1)*S;
          if(fill){g.fillStyle=fill;g.fillRect(x,y,w,h);}if(stroke){g.strokeStyle=stroke;g.lineWidth=1;g.strokeRect(x+.5,y+.5,w-1,h-1);}}
        let shown=-1,dec=null,hl=null;
        // Hovering: a row of the line or a box on the map shows what it is (tip) and stands out on the map (spot).
        const tip=document.createElement('div');tip.id='tip';document.body.appendChild(tip);
        function costLine(c){return 'cost '+c[8].toFixed(1)+': distance +'+c[1].toFixed(1)+', slope +'+c[3].toFixed(1)+(c[9]?' (steep)':'')+', water +'+c[5].toFixed(1)+', buildings +'+c[7].toFixed(1);}
        function rivalTip(o,i){return '<b>Waiting, #'+(i+1)+' in line</b><br>'+esc(o.n||'?')+'<br><span class="mut">'+costLine(o.c)+' (when it joined)</span>';}
        function decTip(d){return '<b>'+(d.t=='grow'?'Growing from':'Dropped')+'</b><br>'+esc(d.n||'?')+'<br><span class="mut">'+costLine(d.c)+'</span>';}
        function evTip(e,i){return '<b>Step '+(i+1)+'</b><br>'+esc(e.n?e.n:e.m)+(e.c?'<br><span class="mut">'+costLine(e.c)+'</span>':e.n?'<br>'+esc(e.m):'');}
        function moveTip(ev){const r=tip.getBoundingClientRect();let x=ev.clientX+14,y=ev.clientY+14;
          if(x+r.width>innerWidth-8)x=ev.clientX-r.width-14;if(y+r.height>innerHeight-8)y=ev.clientY-r.height-14;tip.style.left=x+'px';tip.style.top=y+'px';}
        function setHl(it,ev){hl=it;if(it){tip.innerHTML=it.tip;tip.style.display='block';if(ev)moveTip(ev);}else tip.style.display='none';draw();}
        // Spotlight: the map darkened round the box, the box bright with a thick outline, and guide lines to the map's edges.
        function spot(b){const[x0,z0,x1,z1]=b;const x=(x0-D.x0)*S,y=(z0-D.z0)*S,w=(x1-x0+1)*S,h=(z1-z0+1)*S;
          g.save();g.fillStyle='rgba(0,0,0,.55)';g.beginPath();g.rect(0,0,cv.width,cv.height);g.rect(x,y,w,h);g.fill('evenodd');
          g.strokeStyle='#4cc9f0aa';g.lineWidth=1;g.setLineDash([3,4]);g.beginPath();
          g.moveTo(x+w/2,0);g.lineTo(x+w/2,y);g.moveTo(x+w/2,y+h);g.lineTo(x+w/2,cv.height);g.moveTo(0,y+h/2);g.lineTo(x,y+h/2);g.moveTo(x+w,y+h/2);g.lineTo(cv.width,y+h/2);g.stroke();
          g.setLineDash([]);g.fillStyle='#4cc9f066';g.fillRect(x,y,w,h);g.lineWidth=3;g.strokeStyle='#ffffff';g.strokeRect(x-2.5,y-2.5,w+5,h+5);
          g.strokeStyle='#4cc9f0';g.strokeRect(x-.5,y-.5,w+1,h+1);g.restore();}
        // What is under the mouse on the map: a waiting spot first, else the smallest box drawn there.
        function hit(wx,wz){const k=+step.value,showRef=document.getElementById('ref').checked,inb=b=>wx>=b[0]&&wx<=b[2]&&wz>=b[1]&&wz<=b[3],area=b=>(b[2]-b[0]+1)*(b[3]-b[1]+1);
          let best=null,ba=1e9;
          if(dec&&dec.o)dec.o.forEach((o,i)=>{if(inb(o.b)&&area(o.b)<ba){best={b:o.b,tip:rivalTip(o,i)};ba=area(o.b);}});
          if(best)return best;
          for(let i=0;i<k;i++){const e=D.ev[i];
            if(!(e.t=='piece'||e.t=='bridge'||e.t=='nobridge'||e.t=='drop'||(showRef&&e.t=='refused')))continue;
            if(inb(e.b)&&area(e.b)<=ba){best={b:e.b,tip:evTip(e,i)};ba=area(e.b);}}
          return best;}
        cv.onmousemove=ev=>{const r=cv.getBoundingClientRect(),wx=D.x0+Math.floor((ev.clientX-r.left)/r.width*W),wz=D.z0+Math.floor((ev.clientY-r.top)/r.height*W);
          const it=hit(wx,wz);if((it&&it.b)!==(hl&&hl.b)){hl=it;draw();}
          // The ground height under the mouse, always, under what is there (if anything).
          const i=wx-D.x0,j=wz-D.z0,hy=hr&&i>=0&&j>=0&&i<W&&j<W?'<span class="mut">'+wx+' '+wz+', ground y '+H[j*W+i]+'</span>':'';
          tip.innerHTML=(it?it.tip+'<br>':'')+hy;tip.style.display=tip.innerHTML?'block':'none';moveTip(ev);};
        cv.onmouseleave=()=>setHl(null);
        function esc(s){return s.replace(/&/g,'&amp;').replace(/</g,'&lt;');}
        const PN=['From the centre on foot','Slope','Distance to water','Buildings placed (all spots)'],PC=['#8a8a8a','#c0504d','#2f6fd6','#e8a33d'];
        function parts(c){return[[c[0]+' blocks',c[1]],['rises '+c[2].toFixed(2)+' per block'+(c[9]?' (steep)':''),c[3]],
          [c[4]<0?'no water near':c[4]+' block'+(c[4]==1?'':'s'),c[5]],[c[6]+' building'+(c[6]==1?'':'s'),c[7]]];}
        function sbar(c,m){return '<span class="sb">'+[c[1],c[3],c[5],c[7]].map((x,i)=>'<i style="width:'+(100*x/m).toFixed(1)+'%;background:'+PC[i]+'"></i>').join('')+'</span>';}
        // Fixed heights, so the panel does not jump as messages change length: the step line always 2 lines
        // (cut short, full text on hover), a decision's reason always room for 3.
        function stepLine(k,m){return '<div class="l2" title="'+esc(m).replace(/"/g,'&quot;')+'"><b>'+k+'.</b> '+esc(m)+'</div>';}
        function curHtml(e,k){let h='<div class="l3" title="'+esc(e.m).replace(/"/g,'&quot;')+'"><b>'+k+'.</b> '+esc(e.m)+'</div>';if(!e.c)return h;
          h+='<div class="h2">Cost now</div><table class="ct">';
          parts(e.c).forEach((p,i)=>{h+='<tr><td><span class="sw" style="background:'+PC[i]+'"></span>'+PN[i]+'</td><td class="mut">'+p[0]+'</td><td class="num">+'+p[1].toFixed(1)+'</td></tr>';});
          h+='<tr class="tot"><td>Total</td><td></td><td class="num">'+e.c[8].toFixed(1)+'</td></tr></table>';
          if(Math.abs(e.qc[8]-e.c[8])>0.05)h+='<div class="mut note">When it joined the line its cost was '+e.qc[8].toFixed(1)+'; its place in line came from that.</div>';
          if(e.o.length){const m=Math.max(e.c[8],...e.o.map(o=>o.c[8]))||1;
            h+='<div class="h2">Next in line (cost when they joined; hover to find on the map)</div><div class="rv">';
            h+='<div class="r me" data-i="-1"><span>this</span>'+sbar(e.qc,m)+'<span class="num">'+e.qc[8].toFixed(1)+(e.qc[9]?' steep':'')+'</span></div>';
            e.o.forEach((o,i)=>{h+='<div class="r" data-i="'+i+'"><span>'+(i+1)+'</span>'+sbar(o.c,m)+'<span class="num">'+o.c[8].toFixed(1)+(o.c[9]?' steep':'')+'</span></div>';});
            h+='</div>';}
          return h;}
        // A bridge decision: its landing (X) and the two places (buildings, or X) whose walk on foot it
        // shortens most, outlined in magenta and joined by a line, with the walk before and with the bridge.
        function drawWorth(e){const cx=b=>((b[0]+b[2])/2-D.x0+0.5)*S,cz=b=>((b[1]+b[3])/2-D.z0+0.5)*S,X=(e.x[0]-D.x0+0.5)*S,Z=(e.x[1]-D.z0+0.5)*S;
          g.save();g.lineWidth=3;g.font='bold 12px system-ui';const M='#ff4fd8';
          // The old way on foot (before this bridge), in orange: each leg along x, then along z, as the
          // walk counts it, over the bridges it already had. Missing when there was no way.
          if(e.old&&e.old.length>1){g.strokeStyle='#ffa31a';g.beginPath();const P=(v,o)=>(v-o+0.5)*S;
            g.moveTo(P(e.old[0][0],D.x0),P(e.old[0][1],D.z0));
            for(let k=1;k<e.old.length;k++){g.lineTo(P(e.old[k][0],D.x0),P(e.old[k-1][1],D.z0));g.lineTo(P(e.old[k][0],D.x0),P(e.old[k][1],D.z0));}
            g.stroke();}
          if(e.pa&&e.pb){g.strokeStyle=M;g.setLineDash([7,4]);g.beginPath();g.moveTo(cx(e.pa),cz(e.pa));g.lineTo(cx(e.pb),cz(e.pb));g.stroke();g.setLineDash([]);
            for(const b of [e.pa,e.pb])if(b[0]!=b[2]||b[1]!=b[3])g.strokeRect((b[0]-D.x0)*S-2,(b[1]-D.z0)*S-2,(b[2]-b[0]+1)*S+4,(b[3]-b[1]+1)*S+4);
            const s='walk: '+(e.db<0?'no way':e.db+' blocks')+' → '+(e.da<0?'no way':e.da+' blocks')+' with the bridge',
              tx=(cx(e.pa)+cx(e.pb))/2-g.measureText(s).width/2,ty=(cz(e.pa)+cz(e.pb))/2-8;
            g.fillStyle='#000b';g.fillRect(tx-3,ty-12,g.measureText(s).width+6,16);g.fillStyle=M;g.fillText(s,tx,ty);}
          g.fillStyle='#fff';g.strokeStyle='#000';g.lineWidth=2;g.beginPath();g.arc(X,Z,6,0,7);g.fill();g.stroke();
          g.fillStyle='#000';g.font='bold 9px system-ui';g.fillText('X',X-3,Z+3);g.restore();}
        function draw(){const k=+step.value,showRef=document.getElementById('ref').checked;g.imageSmoothingEnabled=false;g.drawImage(base,0,0,W*S,W*S);
          const pr=new Set();for(let i=0;i<k;i++)if(D.ev[i].t=='prune')pr.add(D.ev[i].b.join());   // taken out by then
          for(let i=0;i<k;i++){const e=D.ev[i];
            if(e.t=='piece'){if(!pr.has(e.b.join()))rect(e,col[e.k]||'#ccc','#0006');}else if(e.t=='bridge')rect(e,col.bridge,'#000');
            else if(e.t=='nobridge'){if(!hideNb.checked)rect(e,null,'#e5484d');}else if(e.t=='drop')rect(e,null,'#9b5de5');else if(showRef&&e.t=='refused')rect(e,null,'#e5484d88');}
          let gi=k-1;while(gi>=0&&D.ev[gi].t!='grow')gi--;if(gi>=0){g.setLineDash([4,3]);rect(D.ev[gi],null,'#ffe14d');g.setLineDash([]);}
          const cur=document.getElementById('cur');
          if(k>0){const e=D.ev[k-1];
            // The latest growth decision up to this step: every piece placed after it grew from it, so its why stays shown.
            let ni=k-1;while(ni>=0&&!D.ev[ni].c)ni--;const d=ni>=0?D.ev[ni]:null;
            dec=d;
            if(d&&d.o){g.font='bold 11px system-ui';d.o.forEach((o,i)=>{rect(o,null,'#4cc9f0');
              g.fillStyle='#4cc9f0';g.fillText(String(i+1),(o.b[0]-D.x0)*S+3,(o.b[1]-D.z0)*S+11);});}
            rect(e,null,'#ffe14d');
            if(e.x)drawWorth(e);
            // Always the same lines in the same places (step: 2 lines; heading: 1; reason: 3), so the cost
            // table and bars below never move as messages change length (the user, 2026-11-27).
            // The first step, where the village goes: every reason in full, one per line.
            if(e.t=='site'){if(shown!==k){cur.innerHTML='<div class="h2">'+k+'. How this spot was chosen</div>'+e.w.map(s=>'<div class="note">'+esc(s)+'</div>').join('');shown=k;}}
            else if(shown!==k){cur.innerHTML=stepLine(k,e.m)+'<div class="whyh">'+(d?'Why it is growing here (step '+(ni+1)+')':'')+'</div>'
              +(d?curHtml(d,ni+1):'<div class="l3 mut">No growth decision yet: the town centre is laying its first pieces.</div>');shown=k;
              cur.querySelectorAll('.r[data-i]').forEach(r=>{const i=+r.dataset.i;
                r.onmouseenter=ev=>{const it=i<0?{b:dec.b,tip:decTip(dec)}:{b:dec.o[i].b,tip:rivalTip(dec.o[i],i)};setHl(it,ev);};
                r.onmousemove=ev=>moveTip(ev);r.onmouseleave=()=>setHl(null);});}}
          else{cur.textContent='Start.';shown=0;dec=null;}
          if(hl)spot(hl.b);
          n.textContent=k+'/'+D.ev.length;[...log.children].forEach((d,i)=>d.classList.toggle('cur',i==k-1));
          // Only the list scrolls (scrollIntoView moved the whole page too, the jitter).
          const c=log.children[k-1];if(c&&!hideLog.checked){const top=c.offsetTop-log.offsetTop;
            if(top<log.scrollTop||top>log.scrollTop+log.clientHeight-c.offsetHeight)log.scrollTop=top-log.clientHeight/2;}}
        let timer=null;const playBtn=document.getElementById('play');
        function tick(){if(+step.value>=D.ev.length){stop();return;}step.value=move(+step.value,1);draw();}
        function stop(){clearInterval(timer);timer=null;playBtn.textContent='Play';}
        playBtn.onclick=()=>{if(timer){stop();return;}if(+step.value>=D.ev.length)step.value=0;timer=setInterval(tick,+document.getElementById('spd').value);playBtn.textContent='Pause';};
        document.getElementById('back').onclick=()=>{step.value=move(+step.value,-1);draw();};
        document.getElementById('fwd').onclick=()=>{step.value=move(+step.value,1);draw();};
        step.oninput=draw;document.getElementById('ref').onchange=draw;draw();
        </script></body></html>
        """;
}
