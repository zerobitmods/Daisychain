package com.daisychain.compat.iris;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.api.v0.IrisProgram;

/**
 * Step P51: optional Iris add-on (client only; touched only when Iris is loaded, see the callers). 26.1 made Daisychain
 * define its own render pipelines for the wrench view; Iris shades only the pipelines it has a program for, so with a
 * shader pack the faded covers, transparent-cover holograms and see-through pipes drew wrong or not at all ("Missing
 * program daisychain:pipeline/... in override list"). Each pipeline gets the program of the vanilla draw it stands in
 * for (1.21.1 drew them with the vanilla translucent and cutout block types, which Iris already knew).
 */
public final class IrisCompat {
    private IrisCompat() {
    }

    /** Faded covers: blended block faces, like the translucent chunk layer. */
    public static void translucentBlocks(RenderPipeline pipeline) {
        IrisApi.getInstance().assignPipeline(pipeline, IrisProgram.TRANSLUCENT);
    }

    /** Opaque or depth-only block faces with alpha cutout, like the cutout chunk layer. */
    public static void cutoutBlocks(RenderPipeline pipeline) {
        IrisApi.getInstance().assignPipeline(pipeline, IrisProgram.TERRAIN_CUTOUT);
    }

    /** Outline lines. */
    public static void lines(RenderPipeline pipeline) {
        IrisApi.getInstance().assignPipeline(pipeline, IrisProgram.LINES);
    }
}
