package com.daisychain.client;

import com.daisychain.Daisychain;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent;

/**
 * Step P28b (26.1): lines drawn over everything (no depth test, no depth writing), for the faint copy of an outline
 * that shows pipes inside walls (FacadeMassPreview; the Settings Copier's highlights later). Replaces 1.21.1's
 * RenderSystem state switching (PasteHighlights.drawThroughWalls), which 26.1 no longer has. Same vertex format and
 * shader as vanilla's lines.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class ThroughWallLines {
    private static final RenderPipeline PIPELINE = RenderPipeline.builder(RenderPipelines.LINES_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "pipeline/lines_through_walls"))
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
            .build();
    static final RenderType TYPE = RenderType.create(Daisychain.MOD_ID + "_lines_through_walls",
            RenderSetup.builder(PIPELINE).createRenderSetup());

    private ThroughWallLines() {
    }

    @SubscribeEvent
    static void registerPipelines(RegisterRenderPipelinesEvent event) {
        event.registerPipeline(PIPELINE);
        if (net.neoforged.fml.ModList.get().isLoaded("iris")) { // step P51
            try {
                com.daisychain.compat.iris.IrisCompat.lines(PIPELINE);
            } catch (LinkageError | RuntimeException e) { // an Iris without this call must not stop the game's start
                Daisychain.LOGGER.warn("Daisychain: this Iris doesn't take our outlines; they may look wrong with "
                        + "shaders", e);
            }
        }
    }
}
