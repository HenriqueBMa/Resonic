import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Makes a world generated with Resonic open without Resonic (the user,
 * 2026-11-22: copying a Resonic world to a server without it failed with
 * "Unknown registry key ... chunk_generator: resonic:noise; Failed to get
 * element ... dimension_type / resonic:overworld_y1").
 *
 * The world's blocks and biomes are ordinary Minecraft data; only level.dat
 * names Resonic: its overworld's generator (resonic:noise, biome source
 * resonic:biomes, settings resonic:overworld_yN) and dimension type
 * (resonic:overworld_yN). This rewrites the overworld entry of level.dat:
 *   generator: minecraft:noise, settings minecraft:overworld,
 *              biome source minecraft:multi_noise, preset minecraft:overworld;
 *   type:      minecraft:overworld for height tier 1 (the same height, y -64
 *              to 320); for a taller tier it keeps resonic:overworld_yN and
 *              writes that dimension type as a datapack in the world
 *              (datapacks/resonic-height), which vanilla can load, so nothing
 *              above y 320 is lost.
 * Resonic's own settings in the generator are dropped. The old level.dat is
 * kept as level.dat.resonic-backup (once). Chunks generated later, beyond
 * what exists, are vanilla terrain: pre-generate the area you want first.
 *
 * Usage (Java 17+, no build step), on a COPY of the world, server stopped:
 *   java ResonicToVanilla.java "path/to/world"
 *
 * A self-contained NBT reader/writer (no Minecraft classes), so it runs
 * anywhere.
 */
public class ResonicToVanilla {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.out.println("usage: java ResonicToVanilla.java <world folder>");
            System.exit(2);
        }
        Path world = Paths.get(args[0]);
        Path levelDat = world.resolve("level.dat");
        if (!Files.exists(levelDat)) throw new FileNotFoundException(levelDat + " not found");

        Named root;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(levelDat))))) {
            root = Nbt.readNamed(in);
        }
        Map<String, Object> data = Nbt.compound(Nbt.compound(root.value).get("Data"));
        Map<String, Object> wgs = Nbt.compound(data.get("WorldGenSettings"));
        Map<String, Object> dims = wgs == null ? null : Nbt.compound(wgs.get("dimensions"));
        Map<String, Object> ow = dims == null ? null : Nbt.compound(dims.get("minecraft:overworld"));
        if (ow == null) throw new IllegalStateException("no Data.WorldGenSettings.dimensions.minecraft:overworld in level.dat");

        String type = ow.get("type") instanceof String s ? s : "";
        Map<String, Object> gen = Nbt.compound(ow.get("generator"));
        String genType = gen != null && gen.get("type") instanceof String s ? s : "";
        if (!genType.startsWith("resonic:") && !type.startsWith("resonic:")) {
            System.out.println("The overworld is not Resonic's (" + genType + ", " + type + "): nothing to do.");
            return;
        }

        // ---- the generator: vanilla's overworld
        Map<String, Object> biomes = new LinkedHashMap<>();
        biomes.put("type", "minecraft:multi_noise");
        biomes.put("preset", "minecraft:overworld");
        Map<String, Object> newGen = new LinkedHashMap<>();
        newGen.put("type", "minecraft:noise");
        newGen.put("biome_source", biomes);
        newGen.put("settings", "minecraft:overworld");
        ow.put("generator", newGen);

        // ---- the dimension type: vanilla's if it is the same height, else a datapack
        String tier = type.startsWith("resonic:overworld_y") ? type.substring("resonic:overworld_y".length()) : "1";
        double t = Double.parseDouble(tier.replace('_', '.'));
        if (t <= 1.0) {
            ow.put("type", "minecraft:overworld");
            System.out.println("Overworld: vanilla generator and dimension type (y -64 to 320).");
        } else {
            int maxY = (int) Math.ceil((63 + 257 * t) / 16.0) * 16;   // ResonicCustom.tierMaxY
            int height = maxY + 64;
            Path pack = world.resolve("datapacks").resolve("resonic-height");
            Path dimFile = pack.resolve("data/resonic/dimension_type/overworld_y" + tier + ".json");
            Files.createDirectories(dimFile.getParent());
            Files.writeString(pack.resolve("pack.mcmeta"),
                "{\n  \"pack\": {\n    \"description\": \"Resonic world height (y -64 to " + maxY + ")\",\n"
                + "    \"min_format\": [94, 1],\n    \"max_format\": [94, 1],\n    \"pack_format\": 94\n  }\n}\n", StandardCharsets.UTF_8);
            Files.writeString(dimFile, DIMENSION_TYPE.replace("__HEIGHT__", String.valueOf(height)), StandardCharsets.UTF_8);
            System.out.println("Overworld: vanilla generator; dimension type " + type + " (y -64 to " + maxY + ") kept, written to " + pack);
        }

        // ---- write, keeping the original once
        Path backup = world.resolve("level.dat.resonic-backup");
        if (!Files.exists(backup)) Files.copy(levelDat, backup);
        Path tmp = world.resolve("level.dat.tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp))))) {
            Nbt.writeNamed(out, root);
        }
        Files.move(tmp, levelDat, StandardCopyOption.REPLACE_EXISTING);
        System.out.println("Done. Original kept as " + backup.getFileName() + ".");
        System.out.println("Chunks not generated yet will be vanilla terrain.");
    }

    /** Resonic's overworld dimension type (data/resonic/dimension_type/overworld_y1.json) with the height left open. */
    static final String DIMENSION_TYPE = """
        {
          "ambient_light": 0.0,
          "attributes": {
            "minecraft:audio/ambient_sounds": {"mood": {"block_search_extent": 8, "offset": 2.0, "sound": "minecraft:ambient.cave", "tick_delay": 6000}},
            "minecraft:audio/background_music": {
              "creative": {"max_delay": 24000, "min_delay": 12000, "sound": "minecraft:music.creative"},
              "default": {"max_delay": 24000, "min_delay": 12000, "sound": "minecraft:music.game"}
            },
            "minecraft:gameplay/bed_rule": {"can_set_spawn": "always", "can_sleep": "when_dark", "error_message": {"translate": "block.minecraft.bed.no_sleep"}},
            "minecraft:gameplay/nether_portal_spawns_piglin": true,
            "minecraft:gameplay/respawn_anchor_works": false,
            "minecraft:visual/cloud_color": "#ccffffff",
            "minecraft:visual/cloud_height": 192.33,
            "minecraft:visual/fog_color": "#c0d8ff",
            "minecraft:visual/sky_color": "#78a7ff"
          },
          "coordinate_scale": 1.0,
          "has_ceiling": false,
          "has_skylight": true,
          "height": __HEIGHT__,
          "infiniburn": "#minecraft:infiniburn_overworld",
          "logical_height": __HEIGHT__,
          "min_y": -64,
          "monster_spawn_block_light_limit": 0,
          "monster_spawn_light_level": {"type": "minecraft:uniform", "max_inclusive": 7, "min_inclusive": 0},
          "timelines": "#minecraft:in_overworld"
        }
        """;

    // ------------------------------------------------------------------------
    // NBT (Java edition, big-endian; compounds keep their order)
    // ------------------------------------------------------------------------

    record Named(String name, byte type, Object value) {}

    /** A list tag: its element type and elements. */
    record NbtList(byte elementType, List<Object> items) {}

    static final class Nbt {
        static final byte END = 0, BYTE = 1, SHORT = 2, INT = 3, LONG = 4, FLOAT = 5, DOUBLE = 6, BYTE_ARRAY = 7,
            STRING = 8, LIST = 9, COMPOUND = 10, INT_ARRAY = 11, LONG_ARRAY = 12;
        /** Types of compound values, by key (identity of the map holding them). */
        static final Map<Map<String, Object>, Map<String, Byte>> TYPES = new IdentityHashMap<>();

        @SuppressWarnings("unchecked")
        static Map<String, Object> compound(Object o) {
            return o instanceof Map ? (Map<String, Object>) o : null;
        }

        static Named readNamed(DataInputStream in) throws IOException {
            byte type = in.readByte();
            String name = in.readUTF();
            return new Named(name, type, read(in, type));
        }

        static Object read(DataInputStream in, byte type) throws IOException {
            switch (type) {
                case BYTE: return in.readByte();
                case SHORT: return in.readShort();
                case INT: return in.readInt();
                case LONG: return in.readLong();
                case FLOAT: return in.readFloat();
                case DOUBLE: return in.readDouble();
                case BYTE_ARRAY: { byte[] a = new byte[in.readInt()]; in.readFully(a); return a; }
                case STRING: return in.readUTF();
                case LIST: {
                    byte et = in.readByte();
                    int n = in.readInt();
                    List<Object> items = new ArrayList<>(Math.max(0, n));
                    for (int i = 0; i < n; i++) items.add(read(in, et));
                    return new NbtList(et, items);
                }
                case COMPOUND: {
                    Map<String, Object> m = new LinkedHashMap<>();
                    Map<String, Byte> types = new HashMap<>();
                    while (true) {
                        byte t = in.readByte();
                        if (t == END) break;
                        String k = in.readUTF();
                        m.put(k, read(in, t));
                        types.put(k, t);
                    }
                    TYPES.put(m, types);
                    return m;
                }
                case INT_ARRAY: { int[] a = new int[in.readInt()]; for (int i = 0; i < a.length; i++) a[i] = in.readInt(); return a; }
                case LONG_ARRAY: { long[] a = new long[in.readInt()]; for (int i = 0; i < a.length; i++) a[i] = in.readLong(); return a; }
                default: throw new IOException("unknown NBT tag type " + type);
            }
        }

        static void writeNamed(DataOutputStream out, Named n) throws IOException {
            out.writeByte(n.type);
            out.writeUTF(n.name);
            write(out, n.type, n.value);
        }

        /** Tag type of a value: kept from reading, or from its Java class for new values. */
        static byte typeOf(Map<String, Object> parent, String key, Object v) {
            Map<String, Byte> types = TYPES.get(parent);
            Byte t = types == null ? null : types.get(key);
            if (t != null && compatible(t, v)) return t;
            if (v instanceof Byte) return BYTE;
            if (v instanceof Short) return SHORT;
            if (v instanceof Integer) return INT;
            if (v instanceof Long) return LONG;
            if (v instanceof Float) return FLOAT;
            if (v instanceof Double) return DOUBLE;
            if (v instanceof byte[]) return BYTE_ARRAY;
            if (v instanceof String) return STRING;
            if (v instanceof NbtList) return LIST;
            if (v instanceof Map) return COMPOUND;
            if (v instanceof int[]) return INT_ARRAY;
            if (v instanceof long[]) return LONG_ARRAY;
            throw new IllegalArgumentException("no NBT type for " + v.getClass());
        }

        static boolean compatible(byte t, Object v) {
            return switch (t) {
                case STRING -> v instanceof String;
                case COMPOUND -> v instanceof Map;
                case LIST -> v instanceof NbtList;
                default -> !(v instanceof String) && !(v instanceof Map) && !(v instanceof NbtList);
            };
        }

        @SuppressWarnings("unchecked")
        static void write(DataOutputStream out, byte type, Object v) throws IOException {
            switch (type) {
                case BYTE -> out.writeByte((Byte) v);
                case SHORT -> out.writeShort((Short) v);
                case INT -> out.writeInt((Integer) v);
                case LONG -> out.writeLong((Long) v);
                case FLOAT -> out.writeFloat((Float) v);
                case DOUBLE -> out.writeDouble((Double) v);
                case BYTE_ARRAY -> { byte[] a = (byte[]) v; out.writeInt(a.length); out.write(a); }
                case STRING -> out.writeUTF((String) v);
                case LIST -> {
                    NbtList l = (NbtList) v;
                    out.writeByte(l.items().isEmpty() ? l.elementType() : l.elementType());
                    out.writeInt(l.items().size());
                    for (Object o : l.items()) write(out, l.elementType(), o);
                }
                case COMPOUND -> {
                    Map<String, Object> m = (Map<String, Object>) v;
                    for (Map.Entry<String, Object> e : m.entrySet()) {
                        byte t = typeOf(m, e.getKey(), e.getValue());
                        out.writeByte(t);
                        out.writeUTF(e.getKey());
                        write(out, t, e.getValue());
                    }
                    out.writeByte(END);
                }
                case INT_ARRAY -> { int[] a = (int[]) v; out.writeInt(a.length); for (int x : a) out.writeInt(x); }
                case LONG_ARRAY -> { long[] a = (long[]) v; out.writeInt(a.length); for (long x : a) out.writeLong(x); }
                default -> throw new IOException("unknown NBT tag type " + type);
            }
        }
    }
}
