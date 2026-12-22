package com.daisychain.client;

import net.minecraft.core.BlockPos;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.MultiBufferSource;
import com.mojang.blaze3d.vertex.PoseStack;
import com.daisychain.registry.ModBlocks;
import com.daisychain.block.BasePipeBlock;
import net.minecraft.client.input.MouseButtonEvent;
import com.daisychain.block.SideState;
import com.daisychain.config.DaisychainClientConfig;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.EnumProperty;

import javax.annotation.Nullable;

/**
 * Step 147: pick the body and line colour of item, fluid and universal pipes, with a live preview.
 * Only on this player's screen (client config). Opened from the mod list's Config button (DaisychainSettingsScreen).
 * Colours are kept here until Done; Cancel / Esc leaves the settings as they were.
 * <p>
 * Step 208 (zerobit's pick, option B): a colour wheel on the right. The disc is hue (around) and saturation (out from
 * the middle) at full brightness; the bar beside it is brightness. It edits the row touched last (Body or Line, marked
 * by a bar left of its label). Wheel, hex box and swatches stay in step; picks too bright for a tint are toned down
 * like typed ones. The disc is drawn once into a small texture, freed when the screen closes.
 */
public final class PipeColourScreen extends Screen {
    private static final int W = 408;
    private static final int H = 196;
    private static final int VIEW_X = 8;
    private static final int VIEW_Y = 40;
    private static final int VIEW_SIZE = 120;
    /** Step 208b: zoom range of the 3D view (pixels per block); 30 fits the whole T. */
    private static final float MIN_ZOOM = 15.0F;
    private static final float MAX_ZOOM = 90.0F;
    private static final int COL_X = 136;
    private static final int SWATCH = 14;
    private static final int SWATCH_STEP = 16;
    private static final int PER_ROW = 8;
    private static final int BODY_Y = 40;
    private static final int LINE_Y = 106;
    /** Body presets (surface colours); -1 = this pipe's default. */
    private static final int[] BODY_PRESETS = {-1, 0x303236, 0x3C4148, 0x464E5A, 0x465268, 0x4E6076, 0x283454,
            0x543E58, 0x602C2C, 0x844E30, 0x7A603A, 0x54583A, 0x2C4834, 0x3E5C5C, 0x5C564E, 0x969AA0};
    /** Line presets; -1 = this pipe's default. */
    private static final int[] LINE_PRESETS = {-1, 0xE28448, 0x80D696, 0xECE0BE, 0xD65C54, 0xB0D65C, 0xF0D250,
            0xE6E8EC, 0x96BEF0, 0x5AD2E6, 0xF08CB4, 0xAA78E6};
    private static final String[] TAB_KEYS = {"item", "fluid", "universal"};
    /** Step 208: the wheel panel (same size as the 3D view), its disc and brightness bar. */
    private static final int WHEEL_X = 276;
    private static final int WHEEL_Y = 40;
    private static final int RADIUS = 46;
    private static final int DISC_X = WHEEL_X + 8;
    private static final int DISC_Y = WHEEL_Y + 8;
    private static final int BAR_X = WHEEL_X + 106;
    private static final int BAR_W = 8;
    private static final Identifier DISC = Identifier.fromNamespaceAndPath("daisychain", "colour_wheel");

    @Nullable
    private final Screen parent;
    /** Picked colours per slot, -1 = default. */
    private final int[] body = new int[3];
    private final int[] line = new int[3];
    private int slot;
    private boolean capped;
    private int left;
    private int top;
    private EditBox bodyHex;
    private EditBox lineHex;
    private boolean syncing;
    private float yaw = -35.0F;
    private float pitch = 28.0F;
    /** Step 208b: scroll over the 3D view to zoom (pixels per block). */
    private float zoom = 30.0F;
    /** What the mouse is dragging: 0 nothing, 1 the 3D view, 2 the disc, 3 the brightness bar. */
    private int dragging;
    /** Step 208: the row the wheel edits, and the wheel's hue / saturation / brightness (0-1). */
    private boolean wheelLine;
    private float hue;
    private float sat;
    private float val;
    @Nullable
    private DynamicTexture disc;

    public PipeColourScreen(@Nullable Screen parent) {
        super(Component.translatable("screen.daisychain.colours.title"));
        this.parent = parent;
        for (int i = 0; i < 3; i++) {
            body[i] = DaisychainClientConfig.pipeColour(i, false);
            line[i] = DaisychainClientConfig.pipeColour(i, true);
        }
    }

    @Override
    protected void init() {
        // Narrower than the screen (320 is the least Minecraft goes to): the 3D view on the left is cut, never the controls.
        left = width < W ? width - W : (width - W) / 2;
        top = (height - H) / 2;
        int[] tabX = {8, 50, 92};
        int[] tabW = {40, 40, 58};
        for (int i = 0; i < 3; i++) {
            int index = i;
            addRenderableWidget(DaisyKey.text(textLeft() + tabX[i], top + 22, tabW[i], 14,
                    () -> Component.translatable("screen.daisychain.colours.tab." + TAB_KEYS[index]), () -> slot == index,
                    DaisyGui.ON, DaisyGui.ON_INK, () -> select(index)));
        }
        bodyHex = hexBox(top + BODY_Y + 46, false);
        lineHex = hexBox(top + LINE_Y + 46, true);
        addRenderableWidget(DaisyKey.text(left + COL_X + 68, top + BODY_Y + 44, 60, 14,
                () -> Component.translatable("screen.daisychain.colours.default"), () -> body[slot] < 0, DaisyGui.ON,
                DaisyGui.ON_INK, () -> pick(false, -1)));
        addRenderableWidget(DaisyKey.text(left + COL_X + 68, top + LINE_Y + 44, 60, 14,
                () -> Component.translatable("screen.daisychain.colours.default"), () -> line[slot] < 0, DaisyGui.ON,
                DaisyGui.ON_INK, () -> pick(true, -1)));
        addRenderableWidget(DaisyKey.text(left + W - 8 - 116, top + H - 20, 56, 14,
                () -> Component.translatable("gui.cancel"), () -> false, DaisyGui.ON, DaisyGui.ON_INK, this::onClose));
        addRenderableWidget(DaisyKey.text(left + W - 8 - 56, top + H - 20, 56, 14,
                () -> Component.translatable("gui.done"), () -> false, DaisyGui.ON, DaisyGui.ON_INK, this::save));
        syncBoxes();
        loadWheel();
    }

    /** Where the tabs and texts start: the panel's left edge, or the window's when the panel is cut there. */
    private int textLeft() {
        return Math.max(left, 0);
    }

    private EditBox hexBox(int y, boolean isLine) {
        EditBox box = addRenderableWidget(new EditBox(font, left + COL_X + 4, y, 56, 9, Component.empty()));
        box.setBordered(false);
        box.setMaxLength(7);
        box.setResponder(text -> {
            if (syncing) {
                return;
            }
            int rgb = DaisychainClientConfig.parseColour(text);
            if (rgb >= 0) {
                set(isLine, rgb);
                wheelLine = isLine;
                loadWheel();
            }
        });
        return box;
    }

    private void select(int index) {
        slot = index;
        capped = false;
        syncBoxes();
        loadWheel();
    }

    /** A swatch or Default: sets the colour and shows it in the hex box. */
    private void pick(boolean isLine, int rgb) {
        set(isLine, rgb);
        syncBoxes();
        wheelLine = isLine;
        loadWheel();
    }

    /** Step 208: the wheel shows the edited row's colour. */
    private void loadWheel() {
        int rgb = shownColour(wheelLine);
        float r = (rgb >> 16 & 0xFF) / 255.0F;
        float g = (rgb >> 8 & 0xFF) / 255.0F;
        float b = (rgb & 0xFF) / 255.0F;
        float max = Math.max(r, Math.max(g, b));
        float range = max - Math.min(r, Math.min(g, b));
        val = max;
        sat = max == 0.0F ? 0.0F : range / max;
        if (range > 0.0F) { // grey keeps the hue it had
            float h = max == r ? (g - b) / range : max == g ? 2.0F + (b - r) / range : 4.0F + (r - g) / range;
            hue = (h / 6.0F + 1.0F) % 1.0F;
        }
    }

    /** Step 208: the wheel moved: its colour goes into the edited row (toned down if too bright) and its hex box. */
    private void fromWheel() {
        set(wheelLine, Mth.hsvToRgb(hue, sat, val) & 0xFFFFFF);
        syncBoxes();
    }

    private void set(boolean isLine, int rgb) {
        int shown = rgb < 0 ? -1 : PipeTints.clamp(slot, isLine, rgb);
        capped = rgb >= 0 && shown != rgb;
        (isLine ? line : body)[slot] = shown;
    }

    private void syncBoxes() {
        syncing = true;
        bodyHex.setValue(hex(shownColour(false)));
        lineHex.setValue(hex(shownColour(true)));
        syncing = false;
    }

    private int shownColour(boolean isLine) {
        int rgb = (isLine ? line : body)[slot];
        return rgb >= 0 ? rgb : isLine ? PipeTints.DEFAULT_LINE[slot] : PipeTints.DEFAULT_SURFACE[slot];
    }

    private static String hex(int rgb) {
        return String.format("#%06x", rgb & 0xFFFFFF);
    }

    private void save() {
        boolean changed = false;
        for (int i = 0; i < 3; i++) {
            if (body[i] != DaisychainClientConfig.pipeColour(i, false)) {
                DaisychainClientConfig.setPipeColour(i, false, body[i]);
                changed = true;
            }
            if (line[i] != DaisychainClientConfig.pipeColour(i, true)) {
                DaisychainClientConfig.setPipeColour(i, true, line[i]);
                changed = true;
            }
        }
        if (changed) {
            DaisychainClientConfig.savePipeColours();
        }
        if (PipeTints.refresh() && minecraft != null && minecraft.levelRenderer != null) {
            minecraft.levelRenderer.allChanged(); // the world's pipes in the new colours
        }
        onClose();
    }

    @Override
    public void removed() {
        if (disc != null && minecraft != null) {
            minecraft.getTextureManager().release(DISC); // closes the texture
            disc = null;
        }
        super.removed();
    }

    @Override
    public void onClose() {
        if (minecraft != null) {
            minecraft.setScreen(parent);
        }
    }

    // ---------------------------------------------------------------- drawing

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(graphics, mouseX, mouseY, partialTick);
        DaisyGui.panel(graphics, left, top, W, H);
        DaisyGui.text(graphics, font, DaisyGui.styled(title), textLeft() + 8, top + 8, DaisyGui.TEXT);
        // Step 208c: next to the title; the 3D view's hint line takes its old place under the view.
        DaisyGui.text(graphics, font, DaisyGui.styled(Component.translatable("screen.daisychain.colours.only_you")),
                textLeft() + 8 + font.width(title) + 8, top + 8, DaisyGui.DIM);
        DaisyGui.round(graphics, left + VIEW_X, top + VIEW_Y, left + VIEW_X + VIEW_SIZE, top + VIEW_Y + VIEW_SIZE,
                DaisyGui.SLOT_EDGE, 1);
        graphics.fill(left + VIEW_X + 1, top + VIEW_Y + 1, left + VIEW_X + VIEW_SIZE - 1, top + VIEW_Y + VIEW_SIZE - 1,
                DaisyGui.SLOT);
        swatches(graphics, false, BODY_Y, BODY_PRESETS, "screen.daisychain.colours.body");
        swatches(graphics, true, LINE_Y, LINE_PRESETS, "screen.daisychain.colours.line");
        field(graphics, bodyHex);
        field(graphics, lineHex);
        if (DaisychainClientConfig.showHints()) {
            DaisyGui.text(graphics, font, DaisyGui.styled(Component.translatable("screen.daisychain.colours.drag")),
                    textLeft() + 8, top + H - 28, DaisyGui.FAINT);
        }
        wheel(graphics);
        if (capped) {
            DaisyGui.text(graphics, font, DaisyGui.styled(Component.translatable("screen.daisychain.colours.capped")),
                    textLeft() + 8, top + H - 16, DaisyGui.WARN_TEXT);
        }
    }

    /** Step 208: the wheel panel: disc, brightness bar, both markers and which row it edits. */
    private void wheel(GuiGraphicsExtractor graphics) {
        int x0 = left + WHEEL_X;
        int y0 = top + WHEEL_Y;
        DaisyGui.round(graphics, x0, y0, x0 + VIEW_SIZE, y0 + VIEW_SIZE, DaisyGui.SLOT_EDGE, 1);
        graphics.fill(x0 + 1, y0 + 1, x0 + VIEW_SIZE - 1, y0 + VIEW_SIZE - 1, DaisyGui.SLOT);
        if (disc == null && minecraft != null) {
            disc = discTexture();
            minecraft.getTextureManager().register(DISC, disc);
        }
        int size = RADIUS * 2;
        // 26.1: the GUI's textured pipeline blends, so the disc's soft edge pixels blend into the panel.
        graphics.blit(RenderPipelines.GUI_TEXTURED, DISC, left + DISC_X, top + DISC_Y, 0.0F, 0.0F, size, size, size,
                size);
        int bx = left + BAR_X;
        int by = top + DISC_Y;
        graphics.fillGradient(bx, by, bx + BAR_W, by + size, 0xFF000000 | Mth.hsvToRgb(hue, sat, 1.0F), 0xFF000000);
        int now = 0xFF000000 | shownColour(wheelLine);
        double angle = hue * Math.PI * 2.0;
        int mx = left + DISC_X + RADIUS + (int) Math.round(Math.cos(angle) * sat * (RADIUS - 1));
        int my = top + DISC_Y + RADIUS + (int) Math.round(Math.sin(angle) * sat * (RADIUS - 1));
        graphics.fill(mx - 3, my - 3, mx + 3, my + 3, DaisyGui.EDGE);
        graphics.fill(mx - 2, my - 2, mx + 2, my + 2, DaisyGui.TEXT);
        graphics.fill(mx - 1, my - 1, mx + 1, my + 1, now);
        int vy = by + Math.round((1.0F - val) * (size - 1));
        graphics.fill(bx - 2, vy - 1, bx + BAR_W + 2, vy + 2, DaisyGui.EDGE);
        graphics.fill(bx - 1, vy, bx + BAR_W + 1, vy + 1, DaisyGui.TEXT);
        Component row = Component.translatable(wheelLine ? "screen.daisychain.colours.line" : "screen.daisychain.colours.body");
        DaisyGui.text(graphics, font, DaisyGui.styled(Component.translatable("screen.daisychain.colours.editing", row)),
                x0 + 4, y0 + VIEW_SIZE - 11, DaisyGui.DIM);
    }

    /** Hue around, saturation outward, full brightness; soft one-pixel edge. Built once per screen. */
    private static DynamicTexture discTexture() {
        int size = RADIUS * 2;
        NativeImage image = new NativeImage(size, size, true);
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                float dx = x + 0.5F - RADIUS;
                float dy = y + 0.5F - RADIUS;
                float dist = (float) Math.sqrt(dx * dx + dy * dy);
                float alpha = Mth.clamp(RADIUS - dist + 0.5F, 0.0F, 1.0F);
                float h = (float) ((Math.atan2(dy, dx) / (Math.PI * 2.0) + 1.0) % 1.0);
                int rgb = Mth.hsvToRgb(h, Math.min(dist / RADIUS, 1.0F), 1.0F) & 0xFFFFFF;
                image.setPixel(x, y, (int) (alpha * 255.0F) << 24 | rgb); // 26.1: setPixel takes ARGB
            }
        }
        DynamicTexture texture = new DynamicTexture(() -> "Daisychain colour wheel", image);
        texture.upload();
        return texture;
    }

    private void swatches(GuiGraphicsExtractor graphics, boolean isLine, int y, int[] presets, String label) {
        DaisyGui.text(graphics, font, DaisyGui.styled(Component.translatable(label)), left + COL_X, top + y + 1,
                isLine == wheelLine ? DaisyGui.TEXT : DaisyGui.DIM);
        if (isLine == wheelLine) { // the row the wheel edits
            graphics.fill(left + COL_X - 4, top + y + 1, left + COL_X - 2, top + y + 9, DaisyGui.TEXT);
        }
        int current = (isLine ? line : body)[slot];
        for (int i = 0; i < presets.length; i++) {
            int x = left + COL_X + i % PER_ROW * SWATCH_STEP;
            int sy = top + y + 12 + i / PER_ROW * SWATCH_STEP;
            int rgb = swatchColour(isLine, presets[i]);
            boolean on = presets[i] < 0 ? current < 0 : current == rgb;
            graphics.fill(x - 1, sy - 1, x + SWATCH + 1, sy + SWATCH + 1, on ? DaisyGui.TEXT : DaisyGui.EDGE);
            graphics.fill(x, sy, x + SWATCH, sy + SWATCH, 0xFF000000 | rgb);
        }
    }

    /** What a preset gives on this pipe (default -> its default colour; too bright -> as bright as it can go). */
    private int swatchColour(boolean isLine, int preset) {
        if (preset < 0) {
            return isLine ? PipeTints.DEFAULT_LINE[slot] : PipeTints.DEFAULT_SURFACE[slot];
        }
        return PipeTints.clamp(slot, isLine, preset);
    }

    private void field(GuiGraphicsExtractor graphics, EditBox box) {
        int x = box.getX() - 4;
        int y = box.getY() - 3;
        DaisyGui.round(graphics, x, y, x + 64, y + 14, box.isFocused() ? DaisyGui.FIELD_HOVER : DaisyGui.FIELD_BORDER, 1);
        graphics.fill(x + 1, y + 1, x + 63, y + 13, DaisyGui.SLOT);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        renderPreview(graphics);
    }

    private void renderPreview(GuiGraphicsExtractor graphics) {
        if (minecraft == null) {
            return;
        }
        Block block = (slot == 0 ? ModBlocks.ITEM_PIPE : slot == 1 ? ModBlocks.FLUID_PIPE : ModBlocks.UNIVERSAL_PIPE).get();
        BlockState center = pipe(block, BasePipeBlock.NORTH, BasePipeBlock.SOUTH, BasePipeBlock.EAST);
        int bodyTint = 0xFF000000 | PipeTints.tintFor(slot, false, body[slot]);
        int lineTint = 0xFF000000 | PipeTints.tintFor(slot, true, line[slot]);
        int x0 = left + VIEW_X;
        int y0 = top + VIEW_Y;
        // 26.1 (step P18): drawn by PipePreview's picture-in-picture renderer. A small T: the middle pipe, a dead end
        // north and south, one block east.
        PipePreview.Scene scene = (pose, buffers) -> {
            draw(pose, buffers, center, 0, 0, 0, bodyTint, lineTint);
            draw(pose, buffers, pipe(block, BasePipeBlock.SOUTH), 0, 0, -1, bodyTint, lineTint);
            draw(pose, buffers, pipe(block, BasePipeBlock.NORTH), 0, 0, 1, bodyTint, lineTint);
            draw(pose, buffers, pipe(block, BasePipeBlock.WEST), 1, 0, 0, bodyTint, lineTint);
        };
        PipePreview.submit(graphics, scene, pitch, yaw, x0 + 1, y0 + 1, x0 + VIEW_SIZE - 1, y0 + VIEW_SIZE - 1, zoom);
    }

    private static void draw(PoseStack pose, MultiBufferSource buffers, BlockState state, int dx, int dy, int dz,
                             int bodyTint, int lineTint) {
        pose.pushPose();
        pose.translate(dx, dy, dz);
        PipePreview.block(state, BlockAndTintGetter.EMPTY, BlockPos.ZERO, pose, buffers,
                // Step P35b: rings (tints 0-11) are the line colour too (step 155), so they follow the picked line.
                tint -> tint == PipeColors.BODY_TINT ? bodyTint
                        : tint == PipeColors.LINE_TINT || tint >= 0 && tint < PipeColors.BAND_TINT ? lineTint
                        : 0xFF000000 | PipeColors.color(state, null, null, tint));
        pose.popPose();
    }

    @SafeVarargs
    private static BlockState pipe(Block block, EnumProperty<SideState>... connected) {
        BlockState state = block.defaultBlockState();
        for (EnumProperty<SideState> side : connected) {
            state = state.setValue(side, SideState.CONNECTED);
        }
        return state;
    }


    // ---------------------------------------------------------------- input

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mouseX = event.x();
        double mouseY = event.y();
        int button = event.button();
        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }
        if (button == 0) {
            if (clickSwatch(mouseX, mouseY, false, BODY_Y, BODY_PRESETS)
                    || clickSwatch(mouseX, mouseY, true, LINE_Y, LINE_PRESETS)) {
                return true;
            }
            for (boolean isLine : new boolean[] {false, true}) { // a row's label picks what the wheel edits
                int ly = top + (isLine ? LINE_Y : BODY_Y);
                if (mouseX >= left + COL_X - 4 && mouseX < left + COL_X + 30 && mouseY >= ly && mouseY < ly + 11) {
                    wheelLine = isLine;
                    loadWheel();
                    return true;
                }
            }
            int x0 = left + VIEW_X;
            int y0 = top + VIEW_Y;
            if (mouseX >= x0 && mouseX < x0 + VIEW_SIZE && mouseY >= y0 && mouseY < y0 + VIEW_SIZE) {
                dragging = 1;
                return true;
            }
            if (wheelAt(mouseX, mouseY, true)) {
                setFocused(null);
                return true;
            }
        }
        return false;
    }

    private boolean clickSwatch(double mouseX, double mouseY, boolean isLine, int y, int[] presets) {
        for (int i = 0; i < presets.length; i++) {
            int x = left + COL_X + i % PER_ROW * SWATCH_STEP;
            int sy = top + y + 12 + i / PER_ROW * SWATCH_STEP;
            if (mouseX >= x && mouseX < x + SWATCH && mouseY >= sy && mouseY < sy + SWATCH) {
                pick(isLine, presets[i]);
                setFocused(null);
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        double mouseX = event.x();
        double mouseY = event.y();
        int button = event.button();
        if (dragging == 1 && button == 0) {
            yaw += (float) dragX * 1.5F;
            pitch = Math.max(-89.0F, Math.min(89.0F, pitch + (float) dragY * 1.5F));
            return true;
        }
        if (dragging > 1 && button == 0) {
            wheelAt(mouseX, mouseY, false);
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        int x0 = left + VIEW_X;
        int y0 = top + VIEW_Y;
        if (mouseX >= x0 && mouseX < x0 + VIEW_SIZE && mouseY >= y0 && mouseY < y0 + VIEW_SIZE) {
            zoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom + (float) scrollY * 3.0F));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        double mouseX = event.x();
        double mouseY = event.y();
        int button = event.button();
        dragging = 0;
        return super.mouseReleased(event);
    }

    /**
     * Step 208: a click (start) or drag on the disc or the brightness bar. A drag that started on one keeps working
     * it when the mouse leaves it (clamped to the edge).
     */
    private boolean wheelAt(double mouseX, double mouseY, boolean start) {
        double cx = left + DISC_X + RADIUS;
        double cy = top + DISC_Y + RADIUS;
        double dx = mouseX - cx;
        double dy = mouseY - cy;
        int bx = left + BAR_X;
        int by = top + DISC_Y;
        if (start) {
            if (dx * dx + dy * dy <= (RADIUS + 1) * (RADIUS + 1)) {
                dragging = 2;
            } else if (mouseX >= bx - 2 && mouseX < bx + BAR_W + 2 && mouseY >= by - 2 && mouseY < by + RADIUS * 2 + 2) {
                dragging = 3;
            } else {
                return false;
            }
        }
        if (dragging == 2) {
            hue = (float) ((Math.atan2(dy, dx) / (Math.PI * 2.0) + 1.0) % 1.0);
            sat = (float) Math.min(Math.sqrt(dx * dx + dy * dy) / (RADIUS - 1), 1.0);
            if (val < 0.05F) { // black can't show a hue; picking one on the disc brings the brightness back
                val = 1.0F;
            }
        } else {
            val = Mth.clamp(1.0F - (float) (mouseY - by) / (RADIUS * 2 - 1), 0.0F, 1.0F);
        }
        fromWheel();
        return true;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
