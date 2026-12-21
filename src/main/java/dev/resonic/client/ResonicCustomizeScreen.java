package dev.resonic.client;

import dev.resonic.Resonic;
import dev.resonic.world.ResonicChunkGenerator;
import dev.resonic.world.ResonicCustom;
import java.util.List;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.presets.WorldPreset;

/**
 * "Customize" screen of the Resonic world types (Create World, World tab).
 *
 *   Height scale     any value 0.5 .. 4; the world gets the smallest height
 *                    tier that fits it (see ResonicCustom);
 *   Horizontal scale xz_scale;
 *   Land             continents / one big island / archipelago;
 *   Land size        diameter in blocks for island and archipelago.
 *
 * Every option has a one-line description under it and a detailed tooltip
 * (texts in assets/resonic/lang/en_us.json, keys resonic.customize.*), and a
 * line near the bottom says what the current choice means in blocks. The
 * layout is computed from the texts, so longer translations still fit.
 *
 * Done replaces the overworld with the one of the fitting height tier and
 * stores all values in its generator (ResonicCustom). Client only.
 */
public final class ResonicCustomizeScreen extends Screen {
    private static final int ROW_W = 300, ROW_H = 20;
    private static final int HINT_COLOR = 0xFF909090, DESC_COLOR = 0xFFB4B4B4, INFO_COLOR = 0xFFE6DCA0;

    /** Real land diameter limits of the island and archipelago types, per unit of horizontal scale (RegionLayout: 0.08 to 1 of 0.9 regions). */
    private static final double LAND_MIN_PER_XZ = 0.08 * 0.9 * 8192, LAND_MAX_PER_XZ = 0.9 * 8192;

    private final CreateWorldScreen parent;
    private double yScale;
    private double xzScale;
    private String landType;
    private int landSize;
    /** More Options (OptionsScreen): the world's own if it has them, else resonic.json's; stored only once that screen was confirmed. */
    private ResonicCustom.Options options;
    private boolean optionsSet;
    /** New centre (ResonicCustom.centerX), set in More Options. */
    private int centerX, centerZ;

    // Layout, computed in init().
    private int left, top;
    /** Rows: y scale, xz scale, land type (the land size row went with the island types, 2026-12-06). */
    private static final int ROWS = 3;
    private final int[] rowY = new int[ROWS];
    private int infoY;
    /** True when the window is too small for the description lines (only tooltips then). */
    private boolean compact;

    public ResonicCustomizeScreen(CreateWorldScreen parent, WorldCreationContext context) {
        super(Component.translatable("resonic.customize.title"));
        this.parent = parent;
        ChunkGenerator g = context.selectedDimensions().overworld();
        ResonicCustom c = g instanceof ResonicChunkGenerator r ? r.custom().orElse(ResonicCustom.DEFAULT) : ResonicCustom.DEFAULT;
        this.xzScale = c.xzScale();
        // Only plates and continents are offered (the user, 2026-12-06); a preset of another type opens as plates.
        this.landType = ResonicCustom.isPlates(c.landType()) || ResonicCustom.CONTINENTS.equals(c.landType()) ? c.landType() : ResonicCustom.PLATES;
        this.landSize = c.landSizeBlocks();
        this.yScale = c.yScale() > 0 ? c.yScale() : 1.0;
        this.optionsSet = c.options().isPresent();
        this.centerX = c.centerX();
        this.centerZ = c.centerZ();
        this.options = c.options().orElseGet(() -> ResonicCustom.Options.of(dev.resonic.config.ResonicConfig.loadOrCreate(
            net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("resonic.json"))));
    }

    // ---- texts ---------------------------------------------------------------

    private static Component yScaleDesc() {
        return Component.translatable("resonic.customize.y_scale.desc");
    }

    private static Component xzScaleDesc() {
        return Component.translatable("resonic.customize.xz_scale.desc");
    }

    private static Component landDesc(String type) {
        return Component.translatable("resonic.customize.land.desc." + type);
    }

    /** Land size applies to the island types only. */
    private static boolean usesSize(String type) {
        return ResonicCustom.ISLAND.equals(type) || ResonicCustom.ARCHIPELAGO.equals(type);
    }

    private static Component landSizeDesc(String type) {
        return Component.translatable(!usesSize(type)
            ? "resonic.customize.land_size.desc.unused" : "resonic.customize.land_size.desc");
    }

    /** What the current choice means in blocks (live numbers). */
    private Component info() {
        if (ResonicCustom.isPlates(landType)) return Component.translatable("resonic.customize.info.plates");
        if (ResonicCustom.CONTINENTS.equals(landType)) {
            return Component.translatable("resonic.customize.info.continents",
                (int) (5000 * xzScale), (int) (6500 * xzScale), (int) (8192 * xzScale));
        }
        int real = (int) Math.max(LAND_MIN_PER_XZ * xzScale, Math.min(landSize, LAND_MAX_PER_XZ * xzScale));
        return Component.translatable("resonic.customize.info.island", real, (int) (8192 * xzScale));
    }

    private List<FormattedCharSequence> wrap(Component text) {
        return getFont().split(text, ROW_W - 4);
    }

    // ---- layout and widgets --------------------------------------------------

    @Override
    protected void init() {
        int line = getFont().lineHeight + 1;
        // Lines under each row: the land row and the size row reserve room for
        // their longest text, so nothing moves when the land type changes.
        int[] lines = {
            wrap(yScaleDesc()).size(),
            wrap(xzScaleDesc()).size(),
            Math.max(wrap(landDesc(ResonicCustom.CONTINENTS)).size(), wrap(landDesc(ResonicCustom.PLATES)).size())
        };
        int head = 2 * line + 10, rows = 0;
        for (int n : lines) rows += ROW_H + 3 + n * line + 7;
        int total = head + rows + 2 * line + 8 + 2 * ROW_H + 4;
        // A very small window (large GUI scale): drop the description lines,
        // the tooltips still explain everything.
        compact = total > height - 4;
        if (compact) {
            java.util.Arrays.fill(lines, 0);
            rows = ROWS * (ROW_H + 6);
            total = head + rows + 2 * line + 8 + 2 * ROW_H + 4;
        }
        left = (width - ROW_W) / 2;
        top = Math.max(6, (height - total) / 2);
        int y = top + head;
        for (int i = 0; i < ROWS; i++) {
            rowY[i] = y;
            y += compact ? ROW_H + 6 : ROW_H + 3 + lines[i] * line + 7;
        }
        infoY = y;
        int buttonsY = y + 2 * line + 8;

        StepSlider ys = addRenderableWidget(new StepSlider(left, rowY[0], ROW_W, ROW_H,
            ResonicCustom.MIN_Y_SCALE, ResonicCustom.MAX_Y_SCALE, 0.05, yScale,
            v -> {
                double tier = ResonicCustom.tierFor(v);
                return Component.translatable("resonic.customize.y_scale", String.format("%.2f", v),
                    ResonicCustom.tierMinY(tier), ResonicCustom.tierMaxY(tier));
            },
            v -> yScale = Math.round(v * 100.0) / 100.0));
        ys.setTooltip(Tooltip.create(Component.translatable("resonic.customize.y_scale.tooltip")));

        StepSlider xs = addRenderableWidget(new StepSlider(left, rowY[1], ROW_W, ROW_H, 0.5, 4.0, 0.25, xzScale,
            v -> Component.translatable("resonic.customize.xz_scale", String.format("%.2f", v)),
            v -> xzScale = v));
        xs.setTooltip(Tooltip.create(Component.translatable("resonic.customize.xz_scale.tooltip")));

        addRenderableWidget(CycleButton.builder((String v) -> Component.translatable("resonic.customize.land." + v), landType)
            .withValues(ResonicCustom.PLATES, ResonicCustom.CONTINENTS)
            .withTooltip(v -> Tooltip.create(Component.translatable("resonic.customize.land.tooltip." + v)))
            .create(left, rowY[2], ROW_W, ROW_H, Component.translatable("resonic.customize.land"), (b, v) -> {
                landType = v;
            }));

        addRenderableWidget(Button.builder(Component.translatable("resonic.options.open"), b -> minecraft.setScreen(new OptionsScreen(this)))
            .tooltip(Tooltip.create(Component.translatable("resonic.options.open.tooltip")))
            .bounds(left, buttonsY, ROW_W, ROW_H).build());
        int half = (ROW_W - 8) / 2;
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> { apply(); onClose(); })
            .bounds(left, buttonsY + ROW_H + 4, half, ROW_H).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose())
            .bounds(left + half + 8, buttonsY + ROW_H + 4, half, ROW_H).build());
    }

    private void apply() {
        ResonicCustom c = new ResonicCustom(xzScale, landType, landSize, yScale);
        apply(parent.getUiState(), (optionsSet ? c.withOptions(options) : c).withCenter(centerX, centerZ));
    }

    /**
     * More Options: every other setting of resonic.json (terrain, climate,
     * coast, rivers) and the random origin, as sliders in two columns, each
     * explained by its tooltip (lang keys resonic.options.*). Done keeps them
     * for the Customize screen's Done; Cancel drops them. Their ranges are
     * the sensible ones; resonic.json itself still takes any value.
     */
    private static final class OptionsScreen extends Screen {
        private static final int COL_W = 150, GAP = 10;
        private final ResonicCustomizeScreen back;
        private final double[] v;
        private boolean origin;
        /** New centre X and Z (blocks), as typed. */
        private int cx, cz;
        /** Where the two centre fields' labels go (x, y each). */
        private final int[] labelAt = new int[4];
        private static final int LABEL_W = 62;

        /** {key, min, max, step} per slider, in the order of Options' fields. */
        private static final Object[][] SLIDERS = {
            {"mountain_height", 0.25, 2.0, 0.05}, {"ocean_depth", 0.25, 2.0, 0.05}, {"detail", 0.0, 2.0, 0.05},
            {"latitude_strength", 0.0, 1.0, 0.05}, {"latitude_period_blocks", 6000.0, 60000.0, 1000.0},
            {"temperature_offset", -0.5, 0.5, 0.05}, {"humidity_offset", -0.5, 0.5, 0.05}, {"biome_blend_blocks", 0.0, 35.0, 1.0},
            {"cliff_share", 0.0, 1.0, 0.05}, {"cliff_height_blocks", 0.0, 80.0, 1.0}, {"lake_frequency", 0.0, 3.0, 0.1},
            {"min_catchment_blocks2", 8000.0, 120000.0, 1000.0}, {"width_coeff", 1.0, 4.0, 0.1}, {"width_exp", 0.3, 0.6, 0.01}
        };

        OptionsScreen(ResonicCustomizeScreen back) {
            super(Component.translatable("resonic.options.title"));
            this.back = back;
            ResonicCustom.Options o = back.options;
            v = new double[] {o.mountainHeight(), o.oceanDepth(), o.detail(), o.latitudeStrength(), o.latitudePeriodBlocks(),
                o.temperatureOffset(), o.humidityOffset(), o.biomeBlendBlocks(), o.cliffShare(), o.cliffHeightBlocks(),
                o.lakeFrequency(), o.minCatchmentBlocks2(), o.widthCoeff(), o.widthExp()};
            v[7] = Math.min(v[7], 35.0);                                   // biome blend: at most 35 (the user, 2026-12-06)
            origin = o.randomOrigin();
            cx = back.centerX;
            cz = back.centerZ;
        }

        @Override
        protected void init() {
            int rowsPerCol = (SLIDERS.length + 4) / 2;                       // then the origin toggle and the two centre fields
            int total = 2 * (font.lineHeight + 1) + 10 + rowsPerCol * (ROW_H + 4) + 8 + ROW_H;
            int x0 = (width - 2 * COL_W - GAP) / 2, y0 = Math.max(6, (height - total) / 2) + 2 * (font.lineHeight + 1) + 10;
            for (int k = 0; k < SLIDERS.length; k++) {
                final int idx = k;
                String key = (String) SLIDERS[k][0];
                double min = (Double) SLIDERS[k][1], max = (Double) SLIDERS[k][2], step = (Double) SLIDERS[k][3];
                int col = k / rowsPerCol, row = k % rowsPerCol;
                StepSlider s = addRenderableWidget(new StepSlider(x0 + col * (COL_W + GAP), y0 + row * (ROW_H + 4), COL_W, ROW_H,
                    min, max, step, v[k], d -> Component.translatable("resonic.options." + key, format(d, step)), d -> v[idx] = d));
                s.setTooltip(Tooltip.create(Component.translatable("resonic.options." + key + ".tooltip")));
            }
            int last = SLIDERS.length;
            addRenderableWidget(CycleButton.onOffBuilder(origin)
                .withTooltip(b -> Tooltip.create(Component.translatable("resonic.options.random_origin.tooltip")))
                .create(x0 + (last / rowsPerCol) * (COL_W + GAP), y0 + (last % rowsPerCol) * (ROW_H + 4), COL_W, ROW_H,
                    Component.translatable("resonic.options.random_origin"), (b, on) -> origin = on));
            // New centre (WorldSettings.centerX): a number field each, its label beside it.
            for (int f = 0; f < 2; f++) {
                final int which = f;
                int cell = last + 1 + f, x = x0 + (cell / rowsPerCol) * (COL_W + GAP), y = y0 + (cell % rowsPerCol) * (ROW_H + 4);
                labelAt[2 * f] = x;
                labelAt[2 * f + 1] = y + (ROW_H - font.lineHeight) / 2 + 1;
                EditBox box = addRenderableWidget(new EditBox(font, x + LABEL_W, y, COL_W - LABEL_W, ROW_H,
                    Component.translatable(f == 0 ? "resonic.options.center_x" : "resonic.options.center_z")));
                box.setMaxLength(9);
                box.setValue(String.valueOf(f == 0 ? cx : cz));
                box.setFilter(s -> s.matches("-?\\d{0,8}"));
                box.setResponder(s -> {
                    int v = 0;
                    try { v = s.isEmpty() || s.equals("-") ? 0 : Integer.parseInt(s); } catch (NumberFormatException ignored) { }
                    if (which == 0) cx = v; else cz = v;
                });
                box.setTooltip(Tooltip.create(Component.translatable("resonic.options.center.tooltip")));
            }            int by = y0 + rowsPerCol * (ROW_H + 4) + 8, half = (2 * COL_W + GAP - 8) / 2;
            addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> {
                back.options = new ResonicCustom.Options(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[9], v[10], v[11], v[12], v[13], origin);
                back.optionsSet = true;
                back.centerX = cx;
                back.centerZ = cz;
                onClose();
            }).bounds(x0, by, half, ROW_H).build());
            addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose()).bounds(x0 + half + 8, by, half, ROW_H).build());
        }

        private static String format(double d, double step) {
            return step >= 1 ? String.valueOf((long) Math.round(d)) : step >= 0.1 ? String.format("%.1f", d) : String.format("%.2f", d);
        }

        @Override
        public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
            super.render(g, mouseX, mouseY, partialTick);
            int rowsPerCol = (SLIDERS.length + 4) / 2;
            int total = 2 * (font.lineHeight + 1) + 10 + rowsPerCol * (ROW_H + 4) + 8 + ROW_H;
            int top = Math.max(6, (height - total) / 2);
            g.drawCenteredString(font, title, width / 2, top, 0xFFFFFFFF);
            g.drawCenteredString(font, Component.translatable("resonic.customize.hint"), width / 2, top + font.lineHeight + 4, HINT_COLOR);
            g.drawString(font, Component.translatable("resonic.options.center_x"), labelAt[0], labelAt[1], 0xFFFFFFFF);
            g.drawString(font, Component.translatable("resonic.options.center_z"), labelAt[2], labelAt[3], 0xFFFFFFFF);
        }

        @Override
        public void onClose() {
            Minecraft.getInstance().setScreen(back);
        }
    }

    /**
     * Puts the settings on the world being created: the overworld is taken from
     * the hidden world preset of the smallest height tier that fits the chosen
     * scale (dimension type + noise settings of that height), and gets the
     * settings attached. The World Type button keeps saying "Resonic". Also
     * used when Re-Create sets the world type (WorldCreationUiStateMixin).
     */
    public static void apply(WorldCreationUiState ui, ResonicCustom custom) {
        double yScale = custom.yScale() > 0 ? custom.yScale() : 1.0;
        ResourceKey<WorldPreset> tierPreset = ResourceKey.create(Registries.WORLD_PRESET,
            Resonic.id(ResonicCustom.tierName(ResonicCustom.tierFor(yScale))));
        ui.updateDimensions((registries, dimensions) -> {
            LevelStem stem = registries.lookupOrThrow(Registries.WORLD_PRESET).get(tierPreset)
                .flatMap(holder -> holder.value().overworld()).orElse(null);
            if (stem != null && stem.generator() instanceof ResonicChunkGenerator r) {
                return new WorldDimensions(WorldDimensions.withOverworld(dimensions.dimensions(), stem.type(), r.withCustom(custom)));
            }
            // Tier preset missing (a datapack removed it): keep the height, apply the rest.
            Resonic.LOGGER.warn("World preset {} not found; height tier left unchanged", tierPreset.identifier());
            return dimensions.overworld() instanceof ResonicChunkGenerator r
                ? dimensions.replaceOverworldGenerator(registries, r.withCustom(custom))
                : dimensions;
        });
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        int line = getFont().lineHeight + 1;
        g.drawCenteredString(getFont(), title, width / 2, top, 0xFFFFFFFF);
        g.drawCenteredString(getFont(), Component.translatable("resonic.customize.hint"), width / 2, top + line + 3, HINT_COLOR);
        Component[] desc = {yScaleDesc(), xzScaleDesc(), landDesc(landType)};
        for (int i = 0; i < ROWS && !compact; i++) {
            int y = rowY[i] + ROW_H + 3;
            for (FormattedCharSequence s : wrap(desc[i])) {
                g.drawString(getFont(), s, left + 2, y, DESC_COLOR);
                y += line;
            }
        }
        int y = infoY;
        for (FormattedCharSequence s : wrap(info())) {
            g.drawCenteredString(getFont(), s, width / 2, y, INFO_COLOR);
            y += line;
        }
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreen(parent);
    }

    /** Slider over [min, max] that snaps to a step. */
    private static final class StepSlider extends AbstractSliderButton {
        private final double min, max, step;
        private final DoubleFunction<Component> label;
        private final DoubleConsumer onChange;

        StepSlider(int x, int y, int w, int h, double min, double max, double step, double initial,
                   DoubleFunction<Component> label, DoubleConsumer onChange) {
            super(x, y, w, h, Component.empty(), Math.max(0, Math.min(1, (initial - min) / (max - min))));
            this.min = min;
            this.max = max;
            this.step = step;
            this.label = label;
            this.onChange = onChange;
            updateMessage();
        }

        private double real() {
            return Math.min(max, min + Math.round(value * (max - min) / step) * step);
        }

        @Override
        protected void updateMessage() {
            setMessage(label.apply(real()));
        }

        @Override
        protected void applyValue() {
            onChange.accept(real());
        }
    }
}
