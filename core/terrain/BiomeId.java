package core.terrain;

/**
 * Every vanilla overworld biome the generator can place. {@link #id} is the
 * Minecraft identifier; the mod maps it to a biome holder (and a datapack may
 * remap it). {@link #color} is for previews only.
 */
public enum BiomeId {
    // oceans
    FROZEN_OCEAN("minecraft:frozen_ocean", 0x7A8FC4), DEEP_FROZEN_OCEAN("minecraft:deep_frozen_ocean", 0x5C6FA8),
    COLD_OCEAN("minecraft:cold_ocean", 0x2F5C9E), DEEP_COLD_OCEAN("minecraft:deep_cold_ocean", 0x234A85),
    OCEAN("minecraft:ocean", 0x2B5FB5), DEEP_OCEAN("minecraft:deep_ocean", 0x1F4690),
    LUKEWARM_OCEAN("minecraft:lukewarm_ocean", 0x2E7CC4), DEEP_LUKEWARM_OCEAN("minecraft:deep_lukewarm_ocean", 0x2462A0),
    WARM_OCEAN("minecraft:warm_ocean", 0x35A7C9), MUSHROOM_FIELDS("minecraft:mushroom_fields", 0xC77DC7),
    // water and coast
    RIVER("minecraft:river", 0x3F76E4), FROZEN_RIVER("minecraft:frozen_river", 0xA0B8F0),
    BEACH("minecraft:beach", 0xE8DFA0), SNOWY_BEACH("minecraft:snowy_beach", 0xF2EFD8), STONY_SHORE("minecraft:stony_shore", 0x8F8F8F),
    // cold
    SNOWY_PLAINS("minecraft:snowy_plains", 0xF4F8F8), ICE_SPIKES("minecraft:ice_spikes", 0xC4E0F0),
    SNOWY_TAIGA("minecraft:snowy_taiga", 0xA8C8B8), TAIGA("minecraft:taiga", 0x3F7A5A),
    OLD_GROWTH_PINE_TAIGA("minecraft:old_growth_pine_taiga", 0x4F6B3F), OLD_GROWTH_SPRUCE_TAIGA("minecraft:old_growth_spruce_taiga", 0x436040),
    // temperate
    PLAINS("minecraft:plains", 0x8DB360), SUNFLOWER_PLAINS("minecraft:sunflower_plains", 0xB5C860),
    FOREST("minecraft:forest", 0x3F8F33), FLOWER_FOREST("minecraft:flower_forest", 0x6FA860),
    BIRCH_FOREST("minecraft:birch_forest", 0x5F9F56), OLD_GROWTH_BIRCH_FOREST("minecraft:old_growth_birch_forest", 0x528F50),
    DARK_FOREST("minecraft:dark_forest", 0x2F5F20), PALE_GARDEN("minecraft:pale_garden", 0xA9B0A4),
    SWAMP("minecraft:swamp", 0x4F6F4F), MEADOW("minecraft:meadow", 0x8FC878), CHERRY_GROVE("minecraft:cherry_grove", 0xF0B0D0),
    // warm and hot
    SAVANNA("minecraft:savanna", 0xBDB25F), SAVANNA_PLATEAU("minecraft:savanna_plateau", 0xA79D64),
    WINDSWEPT_SAVANNA("minecraft:windswept_savanna", 0xD0C070),
    JUNGLE("minecraft:jungle", 0x3F9F10), SPARSE_JUNGLE("minecraft:sparse_jungle", 0x6FAF30), BAMBOO_JUNGLE("minecraft:bamboo_jungle", 0x60A018),
    MANGROVE_SWAMP("minecraft:mangrove_swamp", 0x5F8F60),
    DESERT("minecraft:desert", 0xF0D890), BADLANDS("minecraft:badlands", 0xD06030),
    WOODED_BADLANDS("minecraft:wooded_badlands", 0xB08050), ERODED_BADLANDS("minecraft:eroded_badlands", 0xF08040),
    // highlands
    WINDSWEPT_HILLS("minecraft:windswept_hills", 0x7F8F7F), WINDSWEPT_FOREST("minecraft:windswept_forest", 0x5F7F5F),
    WINDSWEPT_GRAVELLY_HILLS("minecraft:windswept_gravelly_hills", 0x909090),
    GROVE("minecraft:grove", 0xC0D8C8), SNOWY_SLOPES("minecraft:snowy_slopes", 0xE0E8F0),
    JAGGED_PEAKS("minecraft:jagged_peaks", 0xF8FCFF), FROZEN_PEAKS("minecraft:frozen_peaks", 0xD0E0F8), STONY_PEAKS("minecraft:stony_peaks", 0xA8A8A0),
    // underground
    DRIPSTONE_CAVES("minecraft:dripstone_caves", 0x866043), LUSH_CAVES("minecraft:lush_caves", 0x7BA331), DEEP_DARK("minecraft:deep_dark", 0x0B2A33);

    public final String id;
    public final int color;

    BiomeId(String id, int color) {
        this.id = id;
        this.color = color;
    }
}
