package com.daisychain.client;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.config.DaisychainClientConfig;
import com.daisychain.item.SettingsCopierItem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.ShapeRenderer;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.BlockOutlineRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.ARGB;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ExtractBlockOutlineRenderStateEvent;

/**
 * While the player holds a wrench, sneaks (step 66) and looks at a pipe, shows the ghost arm ("hologram") of the one side being looked at
 * (step 34b, zerobit): light blue for an open side, red for a side set to Off. Every armless side can still be clicked
 * (the click shape includes all ghost arms for wrench holders, see BasePipeBlock.getShape); only the looked-at one is
 * drawn, as a soft see-through box with a faint edge (step 60). The black selection outline is redrawn as the pipe itself, without any ghost arms (step 58: the hologram
 * already shows the ghost, and a black copy inside it looked like stray lines).
 * Only the one pipe under the crosshair. Client only; nothing is sent to the server.
 * <p>
 * 26.1 (step P22): the hologram is drawn after the translucent blocks (from WrenchCoverOverlay, step P25) with
 * Minecraft's debug quads (both sides, P24) and line render types (the old chained-box helpers are gone); the outline goes through a custom outline renderer added in
 * ExtractBlockOutlineRenderStateEvent (RenderHighlightEvent is gone), drawn like vanilla's.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class WrenchGhostRenderer {
    private static final float RED = 0.35F;
    private static final float GREEN = 0.85F;
    private static final float BLUE = 1.0F;
    /** Set to Off: red. */
    private static final float OFF_RED = 1.0F;
    private static final float OFF_GREEN = 0.35F;
    private static final float OFF_BLUE = 0.3F;
    private static final float FILL_ALPHA = 0.18F;
    private static final float LINE_ALPHA = 0.6F;
    /**
     * Step 61: the hologram is the arm's exact size, a hair smaller (0.03 px a side) so its faces never flicker
     * against the block next to it. (It used to be 0.16 px bigger a side, which made it look larger than the pipe.)
     */
    private static final double GROW = -0.002;
    private static final AABB[] GHOST_BOXES = new AABB[6];
    /** Step 55: the outline shown when the crosshair is on the middle of a pipe while holding the Settings Copier. */

    static {
        for (int i = 0; i < 6; i++) {
            GHOST_BOXES[i] = BasePipeBlock.armBounds(i).inflate(GROW);
        }
    }

    private WrenchGhostRenderer() {
    }

    /** The armless side the player is looking at on this pipe (as a bit), or 0. */
    private static int lookedAtGhost(Minecraft minecraft, BlockHitResult hit, BlockState state) {
        BlockPos pos = hit.getBlockPos();
        int ghosts = BasePipeBlock.ghostArmMask(minecraft.level, pos, state);
        int bit = 1 << BasePipeBlock.targetedSide(state, pos, hit).get3DDataValue();
        return ghosts & bit;
    }

    /**
     * Draws the ghost arm, if any. Called by WrenchCoverOverlay after its faded covers and redrawn neighbor faces
     * (step P25: drawn before them, those opaque redrawn faces painted over the fill wherever they were behind it).
     */
    static void draw(PoseStack poseStack, Vec3 camera, MultiBufferSource.BufferSource buffers) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null || minecraft.level == null || minecraft.hitResult == null
                || minecraft.hitResult.getType() != HitResult.Type.BLOCK
                || !(minecraft.hitResult instanceof BlockHitResult hit)
                || !BasePipeBlock.isHoldingWrench(minecraft.player)
                || !minecraft.player.isSecondaryUseActive() // step 66: only while sneaking
                || BasePipeBlock.clientGhostsHidden()) { // step 68: hidden while the click-through key is held
            return;
        }
        BlockPos pos = hit.getBlockPos();
        BlockState state = minecraft.level.getBlockState(pos);
        int ghost = lookedAtGhost(minecraft, hit, state);
        if (ghost == 0) {
            return;
        }
        int side = Integer.numberOfTrailingZeros(ghost);
        boolean off = (BasePipeBlock.offMask(minecraft.level, pos, state) & ghost) != 0;

        // Step 60 (zerobit chose "glass + faint outline"): a soft see-through fill with a fainter edge.
        float r = off ? OFF_RED : RED;
        float g = off ? OFF_GREEN : GREEN;
        float b = off ? OFF_BLUE : BLUE;
        AABB box = GHOST_BOXES[side];
        poseStack.pushPose();
        poseStack.translate(pos.getX() - camera.x, pos.getY() - camera.y, pos.getZ() - camera.z);
        // Step P24: debug quads draw both sides of each face (no culling), so the box reads as filled from any
        // angle, every face shaded (the culled filled-box type looked like an outline only).
        filledBox(poseStack.last(), buffers.getBuffer(RenderTypes.debugQuads()), box,
                ARGB.colorFromFloat(FILL_ALPHA, r, g, b));
        buffers.endBatch(RenderTypes.debugQuads());
        ShapeRenderer.renderShape(poseStack, buffers.getBuffer(RenderTypes.lines()), Shapes.create(box), 0, 0, 0,
                ARGB.colorFromFloat(LINE_ALPHA, r, g, b), lineWidth(minecraft));
        buffers.endBatch(RenderTypes.lines());
        poseStack.popPose();
    }

    /** The six faces of a box as quads, wound outward (same order as vanilla's cuboid gizmo). */
    private static void filledBox(PoseStack.Pose pose, VertexConsumer out, AABB box, int color) {
        float x0 = (float) box.minX, y0 = (float) box.minY, z0 = (float) box.minZ;
        float x1 = (float) box.maxX, y1 = (float) box.maxY, z1 = (float) box.maxZ;
        quad(pose, out, color, x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1);
        quad(pose, out, color, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0);
        quad(pose, out, color, x0, y0, z0, x0, y1, z0, x1, y1, z0, x1, y0, z0);
        quad(pose, out, color, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1);
        quad(pose, out, color, x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0);
        quad(pose, out, color, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1);
    }

    private static void quad(PoseStack.Pose pose, VertexConsumer out, int color, float ax, float ay, float az,
                             float bx, float by, float bz, float cx, float cy, float cz, float dx, float dy, float dz) {
        out.addVertex(pose, ax, ay, az).setColor(color);
        out.addVertex(pose, bx, by, bz).setColor(color);
        out.addVertex(pose, cx, cy, cz).setColor(color);
        out.addVertex(pose, dx, dy, dz).setColor(color);
    }

    private static float lineWidth(Minecraft minecraft) {
        return minecraft.gameRenderer.getGameRenderState().windowRenderState.appropriateLineWidth;
    }

    /**
     * The black selection outline for a pipe while holding a wrench or the Settings Copier.
     * <ul>
     *   <li>Wrench (step 58): the pipe as it really is, never any ghost arms. Vanilla would outline every ghost arm,
     *   because they're all in the click shape; the looked-at one is shown by the hologram instead. The wrench has no
     *   "middle": a click there changes the side you're facing, which the hologram or the arm already shows.</li>
     *   <li>Settings Copier with the crosshair on the middle of the pipe (step 55, zerobit): only the middle cube is
     *   outlined, so it's clear a sneak-click there pastes to the whole network. Anywhere else: vanilla's outline.</li>
     * </ul>
     */
    @SubscribeEvent
    public static void onExtractOutline(ExtractBlockOutlineRenderStateEvent event) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null) {
            return;
        }
        boolean wrench = BasePipeBlock.isHoldingWrench(minecraft.player);
        if (!wrench && !holdingCopier(minecraft.player)) {
            return;
        }
        BlockState state = event.getBlockState();
        if (!(state.getBlock() instanceof BasePipeBlock)) {
            return;
        }
        BlockPos pos = event.getBlockPos();
        VoxelShape shape;
        if (wrench) {
            shape = BasePipeBlock.outlineFor(event.getLevel(), pos, state, false); // Step 146: as drawn
            if (WrenchSeeThrough.isActive() && PipeBlockModel.coverOf(event.getLevel(), pos, state) != null) {
                // Step P27: a covered pipe in the see-through view has its faces on the block surface (a pull cap's
                // end) drawn EDGE_INSET inside; trim the outline the same way so it doesn't stick out past them.
                int continuing = PipeBlockModel.continuingSides(event.getLevel(), pos, state);
                shape = Shapes.join(shape, Shapes.box(PipeBlockModel.insetLow(0, continuing),
                        PipeBlockModel.insetLow(1, continuing), PipeBlockModel.insetLow(2, continuing),
                        PipeBlockModel.insetHigh(0, continuing), PipeBlockModel.insetHigh(1, continuing),
                        PipeBlockModel.insetHigh(2, continuing)), BooleanOp.AND);
            }
        } else if (state.getValue(BasePipeBlock.COVER) == com.daisychain.block.CoverShape.GHOST) {
            // Step 146: a transparent-covered pipe can't be seen without a wrench, so a lone middle box
            // floated in the air; show the whole pipe as it would be drawn.
            shape = BasePipeBlock.outlineFor(event.getLevel(), pos, state, true);
        } else if (BasePipeBlock.isCoreHit(state, pos, event.getHitResult().getLocation())) {
            shape = BasePipeBlock.coreOutlineFor(state); // Step 146: the middle cube as drawn
        } else {
            return;
        }
        VoxelShape drawn = shape;
        event.addCustomRenderer((outline, buffers, poseStack, translucentPass, level) ->
                drawOutline(outline, drawn, buffers, poseStack, translucentPass, level));
    }

    /** Vanilla's outline (same pass, colours and width), around our shape instead of the block's. */
    private static boolean drawOutline(BlockOutlineRenderState outline, VoxelShape shape,
                                       MultiBufferSource.BufferSource buffers, PoseStack poseStack,
                                       boolean translucentPass, LevelRenderState level) {
        if (outline.isTranslucent() != translucentPass) {
            return true; // vanilla draws nothing in this pass either
        }
        Vec3 camera = level.cameraRenderState.pos;
        BlockPos pos = outline.pos();
        double x = pos.getX() - camera.x;
        double y = pos.getY() - camera.y;
        double z = pos.getZ() - camera.z;
        if (outline.highContrast()) {
            ShapeRenderer.renderShape(poseStack, buffers.getBuffer(RenderTypes.secondaryBlockOutline()), shape, x, y,
                    z, 0xFF000000, 7.0F);
        }
        int color = outline.highContrast() ? 0xFF57FFE1 : ARGB.black(102);
        ShapeRenderer.renderShape(poseStack, buffers.getBuffer(RenderTypes.lines()), shape, x, y, z, color,
                lineWidth(Minecraft.getInstance()));
        buffers.endLastBatch();
        return true;
    }

    /** Reads the hologram setting once per tick for BasePipeBlock.getShape (toggled with the Bloom Wrench). */
    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        // Step 72: the client setting turns them off for good.
        BasePipeBlock.setClientGhostsHidden(!DaisychainClientConfig.wrenchHolograms());
    }

    private static boolean holdingCopier(Player player) {
        return player.getMainHandItem().getItem() instanceof SettingsCopierItem
                || player.getOffhandItem().getItem() instanceof SettingsCopierItem;
    }
}
