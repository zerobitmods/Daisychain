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
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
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
 * light). With the cover faded both showed. The overlay also draws those faces, opaque, smooth-lit as if the covered
 * spot were open (P25) and with a depth offset so they sit in front of the chunk mesh's copy (P26); the faded covers
 * blend over them. Those neighbor blocks are checked every {@link #VERIFY_TICKS} ticks, so breaking or placing one next
 * to a covered pipe rebuilds. (Ported to 26.1 in step P23.)
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class WrenchCoverOverlay {
    private static final Logger LOGGER = LogUtils.getLogger();
    /** Shortest gap between two rebuilds. Mass facade apply changes many pipes at once: one rebuild, not one each. */
    private static final int REBUILD_TICKS = 5;
    /** Step 129d: how often the blocks next to opaque-covered pipes are checked for changes. */
    private static final int VERIFY_TICKS = 10;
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
    /**
     * Step P26: the redrawn neighbor faces: opaque, drawn first, nudged toward the camera by a depth offset (the
     * same as Minecraft's decal pipelines) so they win over the chunk mesh's copy in the same plane. 1.21.1 moved
     * them 1/512 of a block toward the pipe instead, which left a hairline gap along their edges that showed through.
     */
    private static final RenderPipeline NEIGHBOR_PIPELINE = RenderPipeline.builder(RenderPipelines.BLOCK_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "pipeline/cover_neighbor_face"))
            .withShaderDefine("ALPHA_CUTOUT", 0.1F)
            .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, true, -1.0F, -10.0F))
            .build();
    /**
     * Step P26b: how far each redrawn neighbor face reaches past its block's edges (in its own plane). It and the
     * chunk mesh's faces beside it are placed with different math, so their shared edges didn't meet exactly and
     * pixel cracks showed the sky through the floor. Overlapping by 1/256 block (1/16 of a texture pixel) closes them.
     */
    private static final float FACE_OVERLAP = 1.0F / 256.0F;
    /** How far a cover's faces may reach out of its block and still be drawn at the screen's edge (bushy leaves). */
    private static final double CULL_MARGIN = 0.5;
    private static RenderType neighborFaces;
    private static RenderType faded;
    private static RenderType depth;

    /**
     * The quads to draw: block position, quad, per-vertex color (ARGB, alpha = fade) and packed light (4 each, step
     * P25: the redrawn neighbor faces have smooth light), and whether it's a redrawn neighbor face (1) or a cover (0).
     */
    private static final List<BakedQuad> QUADS = new ArrayList<>();
    private static long[] positions = new long[256];
    private static int[] colors = new int[1024];
    private static int[] lights = new int[1024];
    private static byte[] neighborFace = new byte[256];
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
    private static final BlockModelLighter LIGHTER = new BlockModelLighter();
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();

    private WrenchCoverOverlay() {
    }

    @SubscribeEvent
    static void registerPipelines(RegisterRenderPipelinesEvent event) {
        event.registerPipeline(FADED_PIPELINE);
        event.registerPipeline(DEPTH_PIPELINE);
        event.registerPipeline(NEIGHBOR_PIPELINE);
        if (net.neoforged.fml.ModList.get().isLoaded("iris")) { // step P51: shader packs draw them too
            try {
                com.daisychain.compat.iris.IrisCompat.translucentBlocks(FADED_PIPELINE);
                com.daisychain.compat.iris.IrisCompat.cutoutBlocks(DEPTH_PIPELINE);
                com.daisychain.compat.iris.IrisCompat.cutoutBlocks(NEIGHBOR_PIPELINE);
            } catch (LinkageError | RuntimeException e) { // an Iris without these calls must not stop the game's start
                LOGGER.warn("Daisychain: this Iris doesn't take the wrench view; covers may look wrong with "
                        + "shaders", e);
            }
        }
    }

    /** sorted: far faces first. Only blended faces need that; the other two write depth, which sorts them itself. */
    private static RenderType type(RenderPipeline pipeline, String name, boolean sorted) {
        RenderSetup.RenderSetupBuilder setup = RenderSetup.builder(pipeline)
                .useLightmap()
                .withTexture("Sampler0", TextureAtlas.LOCATION_BLOCKS, () -> RenderSystem.getSamplerCache()
                        .getSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR,
                                FilterMode.NEAREST, true));
        if (sorted) {
            setup.sortOnUpload();
        }
        return RenderType.create(Daisychain.MOD_ID + "_" + name, setup.createRenderSetup());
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
        if (level != builtLevel) {
            stop();
            seenChanges = changes;
            dirty = true;
            cooldown = 0;
        } else if (changes != seenChanges) {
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
                        int rgb = index >= 0 ? PipeColors.coverColor(cover, level, pos, index) : 0xFFFFFF;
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
        OpenSpots view = new OpenSpots(level);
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
                        // Step P25: vanilla's smooth lighting and corner shading, as the chunk mesh would draw this
                        // face if the covered spots were open (see OpenSpots), so it blends into the floor around it.
                        LIGHTER.prepareQuadAmbientOcclusion(view, neighbor, next, quad, INSTANCE);
                        INSTANCE.multiplyColor(0xFF000000 | rgb);
                        add(next, quad, INSTANCE, 1);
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

    private static void add(BlockPos pos, BakedQuad quad, int color, int light, int kind) {
        int i = grow(pos, quad, kind);
        java.util.Arrays.fill(colors, i * 4, i * 4 + 4, color);
        java.util.Arrays.fill(lights, i * 4, i * 4 + 4, light);
    }

    private static void add(BlockPos pos, BakedQuad quad, QuadInstance instance, int kind) {
        int i = grow(pos, quad, kind);
        for (int v = 0; v < 4; v++) {
            colors[i * 4 + v] = instance.getColor(v);
            lights[i * 4 + v] = instance.getLightCoords(v);
        }
    }

    private static int grow(BlockPos pos, BakedQuad quad, int kind) {
        int i = QUADS.size();
        if (i == positions.length) {
            positions = java.util.Arrays.copyOf(positions, i * 2);
            colors = java.util.Arrays.copyOf(colors, i * 8);
            lights = java.util.Arrays.copyOf(lights, i * 8);
            neighborFace = java.util.Arrays.copyOf(neighborFace, i * 2);
        }
        QUADS.add(quad);
        positions[i] = pos.asLong();
        neighborFace[i] = (byte) kind;
        return i;
    }

    /**
     * Step P25: the level as the chunk mesh would see it if opaque covers let light through: every spot holding a
     * solid-covered pipe reports the light it would have if it were open ({@link #openSpotLight}); blocks, shapes and
     * everything else are the real ones, so corner shading matches the faces around (they treat the covered pipe as a
     * solid block too).
     */
    private record OpenSpots(ClientLevel level) implements BlockAndTintGetter {
        @Override
        public int getBrightness(LightLayer layer, BlockPos pos) {
            BlockState state = level.getBlockState(pos);
            if (state.getBlock() instanceof BasePipeBlock && state.getValue(BasePipeBlock.COVER) == CoverShape.SOLID) {
                int open = openSpotLight(level, pos);
                return layer == LightLayer.SKY ? LightCoordsUtil.sky(open) : LightCoordsUtil.block(open);
            }
            return level.getBrightness(layer, pos);
        }

        @Override
        public CardinalLighting cardinalLighting() {
            return level.cardinalLighting();
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver color) {
            return level.getBlockTint(pos, color);
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return level.getLightEngine();
        }

        @Override
        public @org.jspecify.annotations.Nullable BlockEntity getBlockEntity(BlockPos pos) {
            return level.getBlockEntity(pos);
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return level.getBlockState(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return level.getFluidState(pos);
        }

        @Override
        public int getHeight() {
            return level.getHeight();
        }

        @Override
        public int getMinY() {
            return level.getMinY();
        }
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
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (Direction direction : DIRECTIONS) {
            at.setWithOffset(pos, direction);
            block = Math.max(block, level.getBrightness(LightLayer.BLOCK, at));
            sky = Math.max(sky, level.getBrightness(LightLayer.SKY, at));
        }
        at.setWithOffset(pos, Direction.UP);
        int skyAbove = level.getBrightness(LightLayer.SKY, at);
        return LightCoordsUtil.pack(Math.max(block - 1, 0), skyAbove == 15 ? 15 : Math.max(sky - 1, 0));
    }

    /**
     * Step P26c: the redrawn neighbor faces go in with the opaque world, before the block outline. Drawn after it,
     * the outline's lines along a covered pipe's bottom edges had already blended with the sky behind them (the
     * floor there isn't in the chunk mesh) and then hid the floor: sky-coloured lines around the pipe (black at 40%
     * over the sky measures 98,118,153; the screenshot showed 109,124,150).
     */
    @SubscribeEvent
    static void onOpaqueFeatures(RenderLevelStageEvent.AfterOpaqueFeatures event) {
        if (QUADS.isEmpty() || !WrenchSeeThrough.isActive() || builtLevel != Minecraft.getInstance().level) {
            return;
        }
        if (neighborFaces == null) {
            neighborFaces = type(NEIGHBOR_PIPELINE, "cover_neighbor_face", false);
        }
        MultiBufferSource.BufferSource buffers = Minecraft.getInstance().renderBuffers().bufferSource();
        draw(event.getPoseStack(), event.getLevelRenderState().cameraRenderState, buffers.getBuffer(neighborFaces), 1);
        buffers.endBatch(neighborFaces);
    }

    @SubscribeEvent
    static void onRenderLevelStage(RenderLevelStageEvent.AfterTranslucentBlocks event) {
        CameraRenderState camera = event.getLevelRenderState().cameraRenderState;
        PoseStack pose = event.getPoseStack();
        MultiBufferSource.BufferSource buffers = Minecraft.getInstance().renderBuffers().bufferSource();
        boolean overlay = !QUADS.isEmpty() && WrenchSeeThrough.isActive()
                && builtLevel == Minecraft.getInstance().level;
        if (overlay) {
            if (faded == null) {
                faded = type(FADED_PIPELINE, "faded_cover", true);
                depth = type(DEPTH_PIPELINE, "faded_cover_depth", false);
            }
            draw(pose, camera, buffers.getBuffer(faded), 0);
            buffers.endBatch(faded);
        }
        // Step P25: the sneak-wrench ghost arm goes over the faded covers and redrawn faces, before the depth pass
        // (which would hide it inside a covered block).
        WrenchGhostRenderer.draw(pose, camera.pos, buffers);
        if (overlay) {
            draw(pose, camera, buffers.getBuffer(depth), 0);
            buffers.endBatch(depth);
        }
    }

    /** Draws the covers (kind 0) or the redrawn neighbor faces (kind 1). */
    private static void draw(PoseStack pose, CameraRenderState view, VertexConsumer out, int kind) {
        Vec3 camera = view.pos;
        INSTANCE.setOverlayCoords(OverlayTexture.NO_OVERLAY);
        boolean first = true;
        boolean visible = false;
        long checked = 0L;
        for (int i = 0; i < QUADS.size(); i++) {
            if (neighborFace[i] != kind) {
                continue;
            }
            long at = positions[i];
            if (first || at != checked) { // a block's quads follow each other, so it is checked once
                first = false;
                checked = at;
                visible = view.cullFrustum.isVisible(new AABB(BlockPos.of(at)).inflate(CULL_MARGIN));
            }
            if (!visible) {
                continue;
            }
            pose.pushPose();
            pose.translate((float) (BlockPos.getX(at) - camera.x), (float) (BlockPos.getY(at) - camera.y),
                    (float) (BlockPos.getZ(at) - camera.z));
            if (kind == 1) {
                Direction.Axis normal = QUADS.get(i).direction().getAxis();
                float grow = 1.0F + 2.0F * FACE_OVERLAP;
                pose.translate(0.5F, 0.5F, 0.5F);
                pose.scale(normal == Direction.Axis.X ? 1.0F : grow, normal == Direction.Axis.Y ? 1.0F : grow,
                        normal == Direction.Axis.Z ? 1.0F : grow);
                pose.translate(-0.5F, -0.5F, -0.5F);
            }
            for (int v = 0; v < 4; v++) {
                INSTANCE.setColor(v, colors[i * 4 + v]);
                INSTANCE.setLightCoords(v, lights[i * 4 + v]);
            }
            out.putBakedQuad(pose.last(), QUADS.get(i), INSTANCE);
            pose.popPose();
        }
    }

}
