package dev.resonic.world;

import com.mojang.brigadier.Command;
import java.util.BitSet;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.level.biome.Biome;

/**
 * /resonic palettes: every category of the biome palettes (BiomePalettes) with
 * its biomes; those that may occur where the player stands in green, the
 * others grey. Biomes in no palette (oceans, rivers, beaches, caves ...) are
 * not listed. Also written to the log in full.
 */
public final class PaletteCommand {
    private PaletteCommand() {}

    public static int run(CommandSourceStack source) {
        if (!(source.getLevel().getChunkSource().getGenerator().getBiomeSource() instanceof ResonicBiomeSource rb)) {
            source.sendFailure(Component.literal("This dimension's biomes are not placed by Resonic."));
            return 0;
        }
        BiomePalettes p = rb.palettes(source.getLevel().getChunkSource().randomState().sampler());
        if (p == null) {
            source.sendFailure(Component.literal("Biome palettes are off in this world (climate.biome_palettes in resonic.json)."));
            return 0;
        }
        BlockPos pos = BlockPos.containing(source.getPosition());
        source.sendSuccess(() -> Component.literal("Biome palettes at " + pos.getX() + " " + pos.getZ() + " (green: may occur here):").withStyle(ChatFormatting.GOLD), false);
        for (int c = 0; c < p.categories.size(); c++) {
            BiomePalettes.Category cat = p.categories.get(c);
            BitSet allowed = p.allowedAt(c, pos.getX(), pos.getZ());
            MutableComponent line = Component.literal(cat.name() + ": ").withStyle(ChatFormatting.WHITE);
            StringBuilder log = new StringBuilder(cat.name()).append(": ");
            List<Holder<Biome>> bs = cat.biomes();
            for (int i = 0; i < bs.size(); i++) {
                String n = BiomePalettes.name(bs.get(i)).replace("minecraft:", "");
                if (i > 0) line.append(Component.literal(", ").withStyle(ChatFormatting.DARK_GRAY));
                line.append(Component.literal(n).withStyle(allowed.get(i) ? ChatFormatting.GREEN : ChatFormatting.GRAY));
                log.append(i > 0 ? ", " : "").append(n).append(allowed.get(i) ? "*" : "");
            }
            source.sendSuccess(() -> line, false);
            dev.resonic.Resonic.LOGGER.info("Biome palette {}", log);
        }
        return Command.SINGLE_SUCCESS;
    }
}
