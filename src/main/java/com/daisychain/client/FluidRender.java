package com.daisychain.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.neoforged.neoforge.client.fluid.FluidTintSource;
import net.neoforged.neoforge.fluids.SimpleFluidContent;

import javax.annotation.Nullable;

/** Draws a fluid as a 16x16 square of its own still texture (for fluid filter entries, step 27). */
final class FluidRender {
    private FluidRender() {
    }

    static void drawFluid(GuiGraphicsExtractor graphics, @Nullable SimpleFluidContent fluid, int x, int y) {
        if (fluid == null || fluid.isEmpty()) {
            return;
        }
        // 26.1: the still sprite and the tint come from the fluid's model (no more IClientFluidTypeExtensions textures).
        FluidModel model = Minecraft.getInstance().getModelManager().getFluidStateModelSet()
                .get(fluid.getFluid().defaultFluidState());
        if (model == null) {
            return;
        }
        TextureAtlasSprite sprite = model.stillMaterial().sprite();
        FluidTintSource tintSource = model.fluidTintSource();
        int tint = tintSource != null ? tintSource.colorAsStack(fluid.copy()) : -1;
        graphics.blitSprite(RenderPipelines.GUI_TEXTURED, sprite, x, y, 16, 16, ChemicalRender.opaqueIfClear(tint));
    }
}
