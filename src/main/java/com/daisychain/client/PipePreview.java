package com.daisychain.client;

import com.daisychain.Daisychain;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.model.BlockDisplayContext;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterPictureInPictureRenderersEvent;
import org.joml.Matrix4f;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntUnaryOperator;

/**
 * Small 3D scenes inside screens: the pipe sides screen's 3D view and the pipe colours screen's preview.
 * <p>
 * 26.1 (step P18): screens can no longer draw blocks straight into the GUI. A scene is drawn into its own texture by a
 * picture-in-picture renderer (registered below), and the screen shows that texture. The view is the same as on
 * 1.21.1: centred, {@code scale} GUI pixels per block, turned by pitch then yaw around the middle block.
 * <p>
 * Each quad gets its own tint index's colour, so a pipe's body, line and rings keep their colours. Client only;
 * screens only (allocates a little per frame).
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
final class PipePreview {
    private static final Direction[] SIDES = Direction.values();
    private static final int FULL_BRIGHT = 15728880;
    private static final BlockDisplayContext DISPLAY_CONTEXT = BlockDisplayContext.create();

    private PipePreview() {
    }

    /** What a scene draws: its blocks, then (optional) outlines on Minecraft's line render type. */
    interface Scene {
        void blocks(PoseStack pose, MultiBufferSource buffers);

        default void lines(PoseStack pose, VertexConsumer lines) {
        }
    }

    /** One frame's scene, placed on the screen at x0..x1, y0..y1 (GUI pixels). */
    record State(Scene scene, float pitch, float yaw, int x0, int y0, int x1, int y1, float scale,
                 @Nullable ScreenRectangle scissorArea, @Nullable ScreenRectangle bounds)
            implements PictureInPictureRenderState {
        State(Scene scene, float pitch, float yaw, int x0, int y0, int x1, int y1, float scale,
              @Nullable ScreenRectangle scissorArea) {
            this(scene, pitch, yaw, x0, y0, x1, y1, scale, scissorArea,
                    PictureInPictureRenderState.getBounds(x0, y0, x1, y1, scissorArea));
        }
    }

    /** Queues a scene for this frame (drawn above what the screen drew before it). */
    static void submit(GuiGraphicsExtractor graphics, Scene scene, float pitch, float yaw, int x0, int y0, int x1,
                       int y1, float scale) {
        graphics.submitPictureInPictureRenderState(new State(scene, pitch, yaw, x0, y0, x1, y1, scale, null));
    }

    @SubscribeEvent
    static void registerRenderer(RegisterPictureInPictureRenderersEvent event) {
        event.register(State.class, Renderer::new);
    }

    static final class Renderer extends PictureInPictureRenderer<State> {
        Renderer(MultiBufferSource.BufferSource buffers) {
            super(buffers);
        }

        @Override
        public Class<State> getRenderStateClass() {
            return State.class;
        }

        @Override
        protected String getTextureLabel() {
            return "daisychain pipe preview";
        }

        /** Centred vertically (the default puts the origin on the bottom edge, for entities standing on it). */
        @Override
        protected float getTranslateY(int height, int guiScale) {
            return height / 2.0F;
        }

        @Override
        protected void renderToTexture(State state, PoseStack pose) {
            Minecraft.getInstance().gameRenderer.getLighting().setupFor(Lighting.Entry.ITEMS_3D);
            // Same turn as 1.21.1's scale(zoom, -zoom, zoom): y up, z toward the viewer.
            pose.scale(1.0F, -1.0F, -1.0F);
            pose.mulPose(Axis.XP.rotationDegrees(state.pitch()));
            pose.mulPose(Axis.YP.rotationDegrees(state.yaw()));
            pose.translate(-0.5F, -0.5F, -0.5F);
            state.scene().blocks(pose, bufferSource);
            bufferSource.endBatch();
            // Chests, signs and the like (see special) are only queued by then; draw them, as GuiEntityRenderer does.
            Minecraft.getInstance().gameRenderer.getFeatureRenderDispatcher().renderAllFeatures();
            bufferSource.endBatch();

            // Step 102: the line shader pulls every line toward the origin by 1/256 (made for the world, where the
            // origin is the camera). Here the origin is the texture's corner, so the outlines would sit a little up
            // and left of the blocks; drawing them 256/255 bigger around that corner cancels it.
            PoseStack linePose = new PoseStack();
            float grow = 256.0F / 255.0F;
            linePose.last().pose().set(new Matrix4f().scale(grow, grow, 1.0F).mul(pose.last().pose()));
            linePose.last().normal().set(pose.last().normal());
            state.scene().lines(linePose, bufferSource.getBuffer(RenderTypes.lines()));
            bufferSource.endBatch();
        }
    }

    /**
     * Draws a block's model at the pose's origin, full-bright; a pipe always without its cover.
     * tint maps a tint index to 0xAARRGGBB; null uses the
     * block's own tint sources (pipes included: their ring and body colours are tint sources since P16). level and pos
     * are what the model and tint sources look at (BlockAndTintGetter.EMPTY / BlockPos.ZERO for a block not in the
     * world).
     */
    static void block(BlockState state, BlockAndTintGetter level, BlockPos pos, PoseStack pose,
                      MultiBufferSource buffers, @Nullable IntUnaryOperator tint) {
        Minecraft minecraft = Minecraft.getInstance();
        BlockStateModel model = minecraft.getModelManager().getBlockStateModelSet().get(state);
        List<BlockStateModelPart> parts = new ArrayList<>();
        if (model instanceof PipeBlockModel pipe) {
            parts.add(pipe.previewPart(level, pos, state));
        } else {
            model.collectParts(level, pos, state, RandomSource.create(42), parts);
        }
        List<BlockTintSource> sources = tint == null ? minecraft.getBlockColors().getTintSources(state) : List.of();
        QuadInstance instance = new QuadInstance();
        instance.setLightCoords(FULL_BRIGHT);
        instance.setOverlayCoords(OverlayTexture.NO_OVERLAY);
        boolean empty = true;
        for (BlockStateModelPart part : parts) {
            for (Direction side : SIDES) {
                empty &= part.getQuads(side).isEmpty();
                quads(part.getQuads(side), state, level, pos, pose, buffers, tint, sources, instance);
            }
            empty &= part.getQuads(null).isEmpty();
            quads(part.getQuads(null), state, level, pos, pose, buffers, tint, sources, instance);
        }
        if (empty) {
            special(minecraft, state, pose);
        }
    }

    /**
     * A block whose model has no faces (chest, shulker box, sign...): its look comes from a special renderer, the one
     * the game uses for a block carried by an enderman. Queued here, drawn by the scene's renderer.
     */
    private static void special(Minecraft minecraft, BlockState state, PoseStack pose) {
        BlockModelRenderState model = new BlockModelRenderState();
        minecraft.getBlockModelResolver().update(model, state, DISPLAY_CONTEXT);
        model.submitMultiLayer(pose, minecraft.gameRenderer.getFeatureRenderDispatcher().getSubmitNodeStorage(),
                FULL_BRIGHT, OverlayTexture.NO_OVERLAY, 0);
    }

    private static void quads(List<BakedQuad> quads, BlockState state, BlockAndTintGetter level, BlockPos pos,
                              PoseStack pose, MultiBufferSource buffers, @Nullable IntUnaryOperator tint,
                              List<BlockTintSource> sources, QuadInstance instance) {
        for (BakedQuad quad : quads) {
            int index = quad.materialInfo().tintIndex();
            int color = -1;
            if (index >= 0) {
                if (tint != null) {
                    color = tint.applyAsInt(index);
                } else if (index < sources.size()) {
                    color = 0xFF000000 | sources.get(index).colorInWorld(state, level, pos);
                }
            }
            instance.setColor(color);
            buffers.getBuffer(quad.materialInfo().itemRenderType()).putBakedQuad(pose.last(), quad, instance);
        }
    }
}
