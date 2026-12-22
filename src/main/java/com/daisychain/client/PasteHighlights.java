package com.daisychain.client;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.net.PasteHighlightPayload;
import com.daisychain.registry.ModItems;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.util.ARGB;
import net.minecraft.util.Util;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import com.daisychain.net.LagHighlightPayload;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import com.daisychain.net.UndoPastePayload;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

import javax.annotation.Nullable;


/**
 * Settings Copier outlines (steps 48e/48f). The server tells this player which pipe sides to outline; each side gets a
 * box around its arm plus a square on the face of the block it touches, so you can see which machine it is. Drawn twice:
 * faint through walls (so a whole network shows) and bright where it's in plain view. Only shown while the player holds
 * the copier. Three groups:
 * <ul>
 *   <li>preview (gold): what the confirming click will change; disappears when the 3 s confirm window ends;</li>
 *   <li>source (white): the side the copier's settings came from, until the next copy or clear;</li>
 *   <li>result (green = pasted, blue = put back by an undo): the latest paste or undo, until the next one replaces it.
 *       So it always shows what Undo would put back.</li>
 * </ul>
 * Step 116: also the red outlines from /daisychain lag (the busiest pull sides), shown for 30 s whatever the player
 * holds.
 * Client only.
 * <p>
 * Step P29 (26.1): the faint copy goes through ThroughWallLines (26.1 has no RenderSystem state switching); boxes are
 * drawn edge by edge here (no allocation per frame), with ARGB colours and the window's line width.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class PasteHighlights {

    private static final int MAX = 8192;
    private static final long PREVIEW_MS = 3000;
    private static final long FADE_MS = 400;

    private static final int GOLD = 0xFFC94A;
    private static final int GREEN = 0x6CE08A;
    private static final int BLUE = 0x5CC4F2;
    private static final int WHITE = 0xFFFFFF;
    /** Step 116: /daisychain lag. */
    private static final int RED = 0xFF4A4A;


    private static final AABB[] ARM_BOXES = new AABB[6];
    private static final AABB[] FACE_BOXES = new AABB[6];

    static {
        for (Direction side : Direction.values()) {
            int i = side.get3DDataValue();
            ARM_BOXES[i] = BasePipeBlock.armBounds(i).inflate(0.03);
            // A flat square just outside the pipe's block, on the face of the neighbor it touches.
            double inset = 0.06;
            double x0 = inset;
            double y0 = inset;
            double z0 = inset;
            double x1 = 1 - inset;
            double y1 = 1 - inset;
            double z1 = 1 - inset;
            double edge = 0.01;
            switch (side) {
                case DOWN -> { y0 = -edge; y1 = edge; }
                case UP -> { y0 = 1 - edge; y1 = 1 + edge; }
                case NORTH -> { z0 = -edge; z1 = edge; }
                case SOUTH -> { z0 = 1 - edge; z1 = 1 + edge; }
                case WEST -> { x0 = -edge; x1 = edge; }
                case EAST -> { x0 = 1 - edge; x1 = 1 + edge; }
            }
            FACE_BOXES[i] = new AABB(x0, y0, z0, x1, y1, z1);
        }
    }

    /** One group of outlined sides in one color. */
    private static final class Group {
        final long[] positions;
        final byte[] sides;
        int count;
        int color;

        Group(int capacity) {
            positions = new long[capacity];
            sides = new byte[capacity];
        }

        void set(long[] newPositions, byte[] newSides, int newColor) {
            count = 0;
            add(newPositions, newSides, newColor);
        }

        void add(long[] newPositions, byte[] newSides, int newColor) {
            color = newColor;
            int n = Math.min(newPositions.length, newSides.length);
            for (int i = 0; i < n && count < positions.length; i++) {
                if (newSides[i] >= 0 && newSides[i] <= 5) {
                    positions[count] = newPositions[i];
                    sides[count] = newSides[i];
                    count++;
                }
            }
        }
    }

    private static final Group preview = new Group(MAX);
    private static final Group source = new Group(1);
    private static final Group result = new Group(MAX);
    private static long previewEnd;
    /**
     * Step 116: the busiest pull sides found by /daisychain lag, red, for 30 s whatever the player holds, and only in
     * the measured dimension (step 116c).
     */
    private static final Group lag = new Group(256);
    private static long lagEnd;
    @Nullable
    private static ResourceKey<Level> lagDimension;

    private PasteHighlights() {
    }

    /** Outlines from the server. See PasteHighlightPayload for the kinds. */
    static void show(byte kind, long[] positions, byte[] sides) {
        switch (kind) {
            case PasteHighlightPayload.PREVIEW -> {
                preview.set(positions, sides, GOLD);
                previewEnd = Util.getMillis() + PREVIEW_MS;
            }
            case PasteHighlightPayload.PASTED -> {
                preview.count = 0;
                result.set(positions, sides, GREEN);
            }
            case PasteHighlightPayload.PASTED_STREAK -> {
                preview.count = 0;
                if (result.color != GREEN) {
                    result.count = 0; // a streak adds to its own green set, never to an undo's blue one
                }
                result.add(positions, sides, GREEN);
            }
            case PasteHighlightPayload.UNDONE -> {
                preview.count = 0;
                result.set(positions, sides, BLUE);
            }
            case PasteHighlightPayload.COPIED -> {
                preview.count = 0;
                source.set(positions, sides, WHITE);
            }
            case PasteHighlightPayload.CLEAR -> {
                preview.count = 0;
                source.count = 0;
                result.count = 0;
            }
            default -> {
            }
        }
    }

    /**
     * Step 116c: the busiest pull sides from /daisychain lag, red, for LagHighlightPayload.SECONDS from now, shown only
     * in the measured dimension (also if the player gets there later, while the time lasts). Replaces the previous ones.
     */
    static void showLag(Identifier dimension, long[] positions, byte[] sides) {
        lag.set(positions, sides, RED);
        lagEnd = Util.getMillis() + LagHighlightPayload.SECONDS * 1000L;
        lagDimension = ResourceKey.create(Registries.DIMENSION, dimension);
    }

    /** The undo and redo keys, only while holding the copier and with no screen open. */
    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft minecraft = Minecraft.getInstance();
        while (CopierKeys.UNDO_PASTE.consumeClick()) {
            if (minecraft.player != null && minecraft.screen == null && holdingCopier(minecraft.player)) {
                ClientPacketDistributor.sendToServer(UndoPastePayload.UNDO);
            }
        }
        while (CopierKeys.REDO_PASTE.consumeClick()) {
            if (minecraft.player != null && minecraft.screen == null && holdingCopier(minecraft.player)) {
                ClientPacketDistributor.sendToServer(UndoPastePayload.REDO);
            }
        }
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        preview.count = 0;
        source.count = 0;
        result.count = 0;
        lag.count = 0;
        lagDimension = null;
    }

    private static boolean holdingCopier(Player player) {
        return player.getMainHandItem().is(ModItems.SETTINGS_COPIER.get())
                || player.getOffhandItem().is(ModItems.SETTINGS_COPIER.get());
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent.AfterTranslucentBlocks event) {
        long now = Util.getMillis();
        if (preview.count > 0 && now >= previewEnd) {
            preview.count = 0;
        }
        if (lag.count > 0 && now >= lagEnd) {
            lag.count = 0;
        }
        if (preview.count + source.count + result.count + lag.count == 0) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null) {
            return;
        }
        boolean copier = preview.count + source.count + result.count > 0 && holdingCopier(minecraft.player);
        boolean showLag = lag.count > 0 && minecraft.level != null && minecraft.level.dimension().equals(lagDimension);
        if (!copier && !showLag) {
            return;
        }
        PoseStack poseStack = event.getPoseStack();
        Vec3 camera = event.getLevelRenderState().cameraRenderState.pos;
        Frustum frustum = event.getLevelRenderState().cameraRenderState.cullFrustum;
        float width = minecraft.gameRenderer.getGameRenderState().windowRenderState.appropriateLineWidth;
        MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
        // The gold preview fades out over its last moments, so the end of the confirm window is visible.
        float previewAlpha = Math.min(1.0F, (previewEnd - now) / (float) FADE_MS);
        float lagAlpha = Math.min(1.0F, (lagEnd - now) / (float) FADE_MS);

        // A side in more than one group is drawn once, in the color that says the most: the gold preview first,
        // then the white copied-from side, then green/blue (so the copied side doesn't show green and white at once).
        // Faint copy drawn through walls.
        VertexConsumer through = buffers.getBuffer(ThroughWallLines.TYPE);
        if (copier) {
            draw(poseStack, through, camera, frustum, result, 0.35F, preview, source, width);
            draw(poseStack, through, camera, frustum, source, 0.35F, preview, null, width);
            draw(poseStack, through, camera, frustum, preview, 0.35F * previewAlpha, null, null, width);
        }
        if (showLag) {
            // Brighter through walls than the copier's outlines: the point is to find them behind walls.
            draw(poseStack, through, camera, frustum, lag, 0.8F * lagAlpha, null, null, width);
        }
        buffers.endBatch(ThroughWallLines.TYPE);

        VertexConsumer lines = buffers.getBuffer(RenderTypes.lines());
        if (copier) {
            draw(poseStack, lines, camera, frustum, result, 1.0F, preview, source, width);
            draw(poseStack, lines, camera, frustum, source, 1.0F, preview, null, width);
            draw(poseStack, lines, camera, frustum, preview, previewAlpha, null, null, width);
        }
        if (showLag) {
            draw(poseStack, lines, camera, frustum, lag, lagAlpha, null, null, width);
        }
        buffers.endBatch(RenderTypes.lines());
    }

    /** True if the group has this side (only checked for the small preview and source groups). */
    private static boolean has(Group group, long position, byte side) {
        if (group == null) {
            return false;
        }
        for (int i = 0; i < group.count; i++) {
            if (group.positions[i] == position && group.sides[i] == side) {
                return true;
            }
        }
        return false;
    }

    private static void draw(PoseStack poseStack, VertexConsumer lines, Vec3 camera, Frustum frustum, Group group,
                             float alpha, Group skipA, Group skipB, float width) {
        if (group.count == 0 || alpha <= 0) {
            return;
        }
        int color = ARGB.color(Math.round(Math.min(alpha, 1.0F) * 255.0F), group.color);
        PoseStack.Pose pose = poseStack.last();
        // Checking a big preview for every result side would be slow; only skip when the preview is small.
        Group skipPreview = skipA != null && skipA.count <= 64 ? skipA : null;
        for (int i = 0; i < group.count; i++) {
            long packed = group.positions[i];
            int bx = BlockPos.getX(packed);
            int by = BlockPos.getY(packed);
            int bz = BlockPos.getZ(packed);
            // The boxes reach at most 0.03 past the block (ARM_BOXES, FACE_BOXES).
            if (!frustum.isVisible(new AABB(bx - 0.1, by - 0.1, bz - 0.1, bx + 1.1, by + 1.1, bz + 1.1))) {
                continue; // out of view: a big paste outlines thousands of sides
            }
            if (has(skipPreview, packed, group.sides[i]) || has(skipB, packed, group.sides[i])) {
                continue;
            }
            float x = (float) (bx - camera.x);
            float y = (float) (by - camera.y);
            float z = (float) (bz - camera.z);
            box(pose, lines, ARM_BOXES[group.sides[i]], x, y, z, color, width);
            box(pose, lines, FACE_BOXES[group.sides[i]], x, y, z, color, width);
        }
    }

    /** The 12 edges of a box moved by (x, y, z). */
    private static void box(PoseStack.Pose pose, VertexConsumer lines, AABB box, float x, float y, float z, int color,
                            float width) {
        float x0 = (float) box.minX + x;
        float y0 = (float) box.minY + y;
        float z0 = (float) box.minZ + z;
        float x1 = (float) box.maxX + x;
        float y1 = (float) box.maxY + y;
        float z1 = (float) box.maxZ + z;
        for (int a = 0; a < 2; a++) {
            float ya = a == 0 ? y0 : y1;
            for (int b = 0; b < 2; b++) {
                float zb = b == 0 ? z0 : z1;
                float xb = b == 0 ? x0 : x1;
                edge(pose, lines, x0, ya, zb, x1, ya, zb, 1, 0, 0, color, width); // along x
                edge(pose, lines, xb, ya, z0, xb, ya, z1, 0, 0, 1, color, width); // along z
                edge(pose, lines, a == 0 ? x0 : x1, y0, zb, a == 0 ? x0 : x1, y1, zb, 0, 1, 0, color, width); // along y
            }
        }
    }

    private static void edge(PoseStack.Pose pose, VertexConsumer lines, float xa, float ya, float za, float xb, float yb,
                             float zb, float nx, float ny, float nz, int color, float width) {
        lines.addVertex(pose, xa, ya, za).setColor(color).setNormal(pose, nx, ny, nz).setLineWidth(width);
        lines.addVertex(pose, xb, yb, zb).setColor(color).setNormal(pose, nx, ny, nz).setLineWidth(width);
    }
}
