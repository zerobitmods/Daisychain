package com.daisychain.client;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.CoverShape;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.item.FacadeItem;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Step 129c: the faded covers of the wrench see-through view ({@link WrenchSeeThrough}), drawn after the translucent
 * chunk layer with the depth test on and depth writing off, so faded faces never hide each other (the chunk-mesh
 * version flickered). The pipes themselves stay in the chunk meshes. Step 134/135: the transparent cover's hologram is
 * drawn here too, full-bright and half see-through.
 * <p>
 * 26.1 (step P21): the 1.21.1 version kept the quads in a vertex buffer of its own; 26.1 replaced that GPU API, so
 * the quads are kept in a list (built on the client thread when the wrench comes out and when a covered pipe appears,
 * changes or goes away, at most every {@link #REBUILD_TICKS} ticks) and written to Minecraft's buffers each frame
 * through two render types of our own: the faded faces (blend, no depth writing), then a depth-only pass (step 134a:
 * without it clouds, rain and particles drawn later painted over the faded covers wherever sky was behind them).
 * Only while a wrench is held.
 * <p>
 * Step 129d: the faces of blocks touching an opaque-covered pipe (the floor under it, a wall beside it) were either
 * missing (the cover hides them in the chunk mesh) or dark (lit from the covered spot, where the cover blocks all
 * light). With the cover faded both showed. The overlay also draws those faces, opaque, lit with the brightest light
 * around the pipe and lifted 1/512 of a block toward the pipe so they sit in front of the chunk mesh's copy; the faded
 * covers blend over them. Those neighbor blocks are checked every {@link #VERIFY_TICKS} ticks, so breaking or placing
 * one next to a covered pipe rebuilds. (Ported to 26.1 in step P23.)
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class WrenchCoverOverlay {
    private static final Logger LOGGER = LogUtils.getLogger();
    /** Shortest gap between two rebuilds. Mass facade apply changes many pipes at once: one rebuild, not one each. */
    private static final int REBUILD_TICKS = 5;
    /** Step 129d: how often the blocks next to opaque-covered pipes are checked for changes. */
    private static final int VERIFY_TICKS = 10;
    /** Step 129d: how far a redrawn neighbor face is moved toward the pipe (in front of the chunk mesh's copy). */
    private static final float FACE_LIFT = 1.0F / 512.0F;
    private static final Direction[] DIRECTIONS = Direction.values();

    /** Faded faces: blended, depth tested, no depth writing. */
    private static final RenderPipeline FADED_PIPELINE = RenderPipeline.builder(RenderPipelines.BLOCK_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "pipeline/faded_cover"))
            .withShaderDefine("ALPHA_CUTOUT", 0.01F)
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, false))
            .build();
    /** Step 134a: depth only, so later weather and particles stay behind the covers; mostly-clear pixels skipped. */
    private static final RenderPipeline DEPTH_PIPELINE = RenderPipeline.builder(RenderPipelines.BLOCK_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "pipeline/faded_cover_depth"))
            .withShaderDefine("ALPHA_CUTOUT", 0.1F)
            .withColorTargetState(new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_NONE))
            .withDepthStencilState(DepthStencilState.DEFAULT)
            .build();
    private static RenderType faded;
    private static RenderType depth;

    /**
     * The quads to draw: block position, quad, color (ARGB, alpha = fade), packed light, and the side a neighbor face
     * is lifted toward (3D data value + 1; 0 = not lifted).
     */
    private static final List<BakedQuad> QUADS = new ArrayList<>();
    private static long[] positions = new long[256];
    private static int[] colors = new int[256];
    private static int[] lights = new int[256];
    private static byte[] lifts = new byte[256];
    /** Step 129d: the neighbors of opaque-covered pipes at the last build (position, state), to spot changes. */
    private static long[] neighborPositions = new long[64];
    private static BlockState[] neighborStates = new BlockState[64];
    private static int neighborCount;
    private static int verifyIn;

    private static ClientLevel builtLevel;
    private static boolean dirty;
    private static int seenChanges;
    private static int cooldown;
    private static boolean warned;

    private static final RandomSource RANDOM = RandomSource.create();
    private static final QuadInstance INSTANCE = new QuadInstance();
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();

    private WrenchCoverOverlay() {
    }

    @SubscribeEvent
    static void registerPipelines(RegisterRenderPipelinesEvent event) {
        event.registerPipeline(FADED_PIPELINE);
        event.registerPipeline(DEPTH_PIPELINE);
    }

    private static RenderType type(RenderPipeline pipeline, String name) {
        return RenderType.create(Daisychain.MOD_ID + "_" + name, RenderSetup.builder(pipeline)
                .useLightmap()
                .withTexture("Sampler0", TextureAtlas.LOCATION_BLOCKS, () -> RenderSystem.getSamplerCache()
                        .getSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR,
                                FilterMode.NEAREST, true))
                .sortOnUpload()
                .createRenderSetup());
    }

    /** Wrench came out: build on the next tick. */
    static void start() {
        dirty = true;
        cooldown = 0;
    }

    /** Wrench went away, or logging out. */
    static void stop() {
        QUADS.clear();
        builtLevel = null;
        dirty = false;
        neighborCount = 0;
        java.util.Arrays.fill(neighborStates, null);
    }

    /** Every client tick while a wrench is held (WrenchSeeThrough). */
    static void tick(Minecraft minecraft, ClientLevel level) {
        int changes = PipeDataBlockEntity.clientCoverChanges();
        if (changes != seenChanges || level != builtLevel) {
            seenChanges = changes;
            dirty = true;
        }
        if (--verifyIn <= 0) {
            verifyIn = VERIFY_TICKS;
            if (!dirty && neighborsChanged(level)) {
                dirty = true;
            }
        }
        if (cooldown > 0) {
            cooldown--;
            return;
        }
        if (dirty && minecraft.player != null) {
            dirty = false;
            cooldown = REBUILD_TICKS;
            rebuild(minecraft, level);
        }
    }

    private static void rebuild(Minecraft minecraft, ClientLevel level) {
        builtLevel = level;
        QUADS.clear();
        neighborCount = 0;
        ChunkPos center = minecraft.player.chunkPosition();
        int radius = minecraft.options.getEffectiveRenderDistance() + 1;
        for (int x = center.x() - radius; x <= center.x() + radius; x++) {
            for (int z = center.z() - radius; z <= center.z() + radius; z++) {
                LevelChunk chunk = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
                if (chunk == null) {
                    continue;
                }
                for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
                    if (blockEntity instanceof PipeDataBlockEntity data && data.hasCover() && !data.isRemoved()) {
                        addNeighborFaces(minecraft, level, data.getBlockPos());
                        addCover(minecraft, level, data.getBlockPos());
                    }
                }
            }
        }
    }

    /** One covered pipe's cover: every face not hidden by its neighbor, faded (the hologram full-bright). */
    private static void addCover(Minecraft minecraft, ClientLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        BlockState cover = PipeBlockModel.coverOf(level, pos, state);
        if (cover == null) {
            return;
        }
        try {
            boolean hologram = FacadeItem.isTransparent(cover);
            int alpha = hologram ? PipeBlockModel.HOLOGRAM_ALPHA : PipeBlockModel.FADE_ALPHA;
            int light = hologram ? LightCoordsUtil.FULL_BRIGHT : lightAround(level, pos);
            int same = PipeBlockModel.sameCoverSides(level, pos, cover);
            List<BlockStateModelPart> parts = new ArrayList<>();
            RANDOM.setSeed(state.getSeed(pos));
            minecraft.getModelManager().getBlockStateModelSet().get(cover).collectParts(level, pos, cover, RANDOM,
                    parts);
            List<BlockTintSource> tints = minecraft.getBlockColors().getTintSources(cover);
            for (BlockStateModelPart part : parts) {
                for (int d = 0; d <= DIRECTIONS.length; d++) {
                    Direction side = d < DIRECTIONS.length ? DIRECTIONS[d] : null;
                    if (side != null) {
                        if ((same & (1 << side.get3DDataValue())) != 0) {
                            continue; // step 135: shared with a same-cover neighbor
                        }
                        BlockPos next = pos.relative(side);
                        if (!Block.shouldRenderFace(level, pos, state, level.getBlockState(next), side)) {
                            continue; // hidden by the block next to it, as in a chunk mesh
                        }
                    }
                    for (BakedQuad quad : part.getQuads(side)) {
                        int index = quad.materialInfo().tintIndex();
                        int rgb = index >= 0 && index < tints.size()
                                ? tints.get(index).colorInWorld(cover, level, pos) & 0xFFFFFF : 0xFFFFFF;
                        if (!hologram && quad.materialInfo().shade()) {
                            rgb = shaded(rgb, level.cardinalLighting().byFace(quad.direction()));
                        }
                        add(pos, quad, alpha << 24 | rgb, light, 0);
                    }
                }
            }
        } catch (RuntimeException e) {
            if (!warned) {
                warned = true;
                LOGGER.warn("Daisychain: couldn't draw the see-through cover at {}; skipping it", pos, e);
            }
        }
    }

    /**
     * Step 129d: for a pipe with an opaque cover, adds the face of each block touching it (the face toward the pipe),
     * opaque and lit as if the cover let light through. Records every neighbor's state so changes trigger a rebuild.
     */
    private static void addNeighborFaces(Minecraft minecraft, ClientLevel level, BlockPos pos) {
        BlockState pipe = level.getBlockState(pos);
        if (!(pipe.getBlock() instanceof BasePipeBlock) || pipe.getValue(BasePipeBlock.COVER) != CoverShape.SOLID) {
            return;
        }
        int light = openSpotLight(level, pos);
        for (Direction direction : DIRECTIONS) {
            BlockPos next = pos.relative(direction);
            if (!level.isLoaded(next)) {
                continue;
            }
            BlockState neighbor = level.getBlockState(next);
            remember(next.asLong(), neighbor);
            if (neighbor.isAir() || neighbor.getBlock() instanceof BasePipeBlock
                    || neighbor.getRenderShape() != RenderShape.MODEL) {
                continue;
            }
            Direction face = direction.getOpposite(); // the neighbor's face that looks at the pipe
            try {
                List<BlockStateModelPart> parts = new ArrayList<>();
                RANDOM.setSeed(neighbor.getSeed(next));
                minecraft.getModelManager().getBlockStateModelSet().get(neighbor).collectParts(level, next, neighbor,
                        RANDOM, parts);
                List<BlockTintSource> tints = minecraft.getBlockColors().getTintSources(neighbor);
                for (BlockStateModelPart part : parts) {
                    for (BakedQuad quad : part.getQuads(face)) {
                        int index = quad.materialInfo().tintIndex();
                        int rgb = index >= 0 && index < tints.size()
                                ? tints.get(index).colorInWorld(neighbor, level, next) & 0xFFFFFF : 0xFFFFFF;
                        if (quad.materialInfo().shade()) {
                            rgb = shaded(rgb, level.cardinalLighting().byFace(quad.direction()));
                        }
                        add(next, quad, 0xFF000000 | rgb, light, face.get3DDataValue() + 1);
                    }
                }
            } catch (RuntimeException e) {
                if (!warned) {
                    warned = true;
                    LOGGER.warn("Daisychain: couldn't redraw the block face at {}; skipping it", next, e);
                }
            }
        }
    }

    private static int shaded(int rgb, float shade) {
        return (int) ((rgb >> 16 & 255) * shade) << 16 | (int) ((rgb >> 8 & 255) * shade) << 8
                | (int) ((rgb & 255) * shade);
    }

    private static void remember(long position, BlockState state) {
        if (neighborCount == neighborPositions.length) {
            neighborPositions = java.util.Arrays.copyOf(neighborPositions, neighborCount * 2);
            neighborStates = java.util.Arrays.copyOf(neighborStates, neighborCount * 2);
        }
        neighborPositions[neighborCount] = position;
        neighborStates[neighborCount] = state;
        neighborCount++;
    }

    /** Step 129d: true if a block next to an opaque-covered pipe changed (or unloaded) since the last build. */
    private static boolean neighborsChanged(ClientLevel level) {
        for (int i = 0; i < neighborCount; i++) {
            POS.set(neighborPositions[i]);
            if (!level.isLoaded(POS) || level.getBlockState(POS) != neighborStates[i]) {
                return true;
            }
        }
        return false;
    }

    private static void add(BlockPos pos, BakedQuad quad, int color, int light, int lift) {
        int i = QUADS.size();
        if (i == positions.length) {
            positions = java.util.Arrays.copyOf(positions, i * 2);
            colors = java.util.Arrays.copyOf(colors, i * 2);
            lights = java.util.Arrays.copyOf(lights, i * 2);
            lifts = java.util.Arrays.copyOf(lifts, i * 2);
        }
        QUADS.add(quad);
        positions[i] = pos.asLong();
        colors[i] = color;
        lights[i] = light;
        lifts[i] = (byte) lift;
    }

    /** The brightest block and sky light of the six neighbors (the cover's own spot is dark if it's opaque). */
    private static int lightAround(ClientLevel level, BlockPos pos) {
        int block = 0;
        int sky = 0;
        for (Direction direction : DIRECTIONS) {
            POS.setWithOffset(pos, direction);
            block = Math.max(block, level.getBrightness(LightLayer.BLOCK, POS));
            sky = Math.max(sky, level.getBrightness(LightLayer.SKY, POS));
        }
        return LightCoordsUtil.pack(block, sky);
    }

    /**
     * Step P24: the light the covered spot would have if it were open (what a floor or wall face next to it is lit
     * with in the chunk mesh): one level below the brightest neighbor, except sky light coming straight down. With
     * the brightest neighbor's light (as 1.21.1 did), the redrawn faces came out a level brighter than the rest of
     * the floor.
     */
    private static int openSpotLight(ClientLevel level, BlockPos pos) {
        int block = 0;
        int sky = 0;
        for (Direction direction : DIRECTIONS) {
            POS.setWithOffset(pos, direction);
            block = Math.max(block, level.getBrightness(LightLayer.BLOCK, POS));
            sky = Math.max(sky, level.getBrightness(LightLayer.SKY, POS));
        }
        POS.setWithOffset(pos, Direction.UP);
        int skyAbove = level.getBrightness(LightLayer.SKY, POS);
        return LightCoordsUtil.pack(Math.max(block - 1, 0), skyAbove == 15 ? 15 : Math.max(sky - 1, 0));
    }

    @SubscribeEvent
    static void onRenderLevelStage(RenderLevelStageEvent.AfterTranslucentBlocks event) {
        if (QUADS.isEmpty() || !WrenchSeeThrough.isActive()) {
            return;
        }
        if (faded == null) {
            faded = type(FADED_PIPELINE, "faded_cover");
            depth = type(DEPTH_PIPELINE, "faded_cover_depth");
        }
        Vec3 camera = event.getLevelRenderState().cameraRenderState.pos;
        PoseStack pose = event.getPoseStack();
        MultiBufferSource.BufferSource buffers = Minecraft.getInstance().renderBuffers().bufferSource();
        draw(pose, camera, buffers.getBuffer(faded));
        buffers.endBatch(faded);
        draw(pose, camera, buffers.getBuffer(depth));
        buffers.endBatch(depth);
    }

    private static void draw(PoseStack pose, Vec3 camera, VertexConsumer out) {
        INSTANCE.setOverlayCoords(OverlayTexture.NO_OVERLAY);
        for (int i = 0; i < QUADS.size(); i++) {
            long at = positions[i];
            pose.pushPose();
            float x = (float) (BlockPos.getX(at) - camera.x);
            float y = (float) (BlockPos.getY(at) - camera.y);
            float z = (float) (BlockPos.getZ(at) - camera.z);
            if (lifts[i] != 0) {
                Direction toward = DIRECTIONS[lifts[i] - 1];
                x += toward.getStepX() * FACE_LIFT;
                y += toward.getStepY() * FACE_LIFT;
                z += toward.getStepZ() * FACE_LIFT;
            }
            pose.translate(x, y, z);
            INSTANCE.setColor(colors[i]);
            INSTANCE.setLightCoords(lights[i]);
            out.putBakedQuad(pose.last(), QUADS.get(i), INSTANCE);
            pose.popPose();
        }
    }

}
