package com.daisychain.client;

import com.daisychain.compat.Chemicals;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;

import javax.annotation.Nullable;

/**
 * Step 178: draws a Mekanism chemical as a 16x16 square of its own texture, tinted with its colour (the way JEI and
 * Mekanism's gauges show it; fluids are drawn the same way by FluidRender). A chemical that doesn't exist here (no
 * Mekanism) is drawn as a plain grey square, so the entry is still visible and can be removed.
 */
final class ChemicalRender {
    private static final int UNKNOWN = 0xFF55585F;

    private ChemicalRender() {
    }

    static void drawChemical(GuiGraphicsExtractor graphics, @Nullable Identifier id, int x, int y) {
        if (id == null) {
            return;
        }
        Chemicals.Look look = Chemicals.look(id);
        if (look == null) {
            graphics.fill(x + 2, y + 2, x + 14, y + 14, UNKNOWN);
            return;
        }
        TextureAtlasSprite sprite = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS)
                .getSprite(look.texture());
        graphics.blitSprite(RenderPipelines.GUI_TEXTURED, sprite, x, y, 16, 16, opaqueIfClear(look.tint()));
    }

    /** A tint with no alpha (0x00RRGGBB) is drawn opaque, as before 26.1. */
    static int opaqueIfClear(int tint) {
        return (tint >>> 24) == 0 ? tint | 0xFF000000 : tint;
    }
}
