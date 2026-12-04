package com.daisychain.client;

import com.daisychain.Daisychain;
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
 * Not ported yet: step 129d's redrawn neighbor faces (the floor or wall touching an opaque-covered pipe looks as it
 * does in the chunk mesh, dark or missing, while the wrench is out).
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class WrenchCoverOverlay {
    private static final Logger LOGGER = LogUtils.getLogger();
    /** Shortest gap between two rebuilds. Mass facade apply changes many pipes at once: one rebuild, not one each. */
    private static final int REBUILD_TICKS = 5;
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

    /** The quads to draw: block position, quad, color (ARGB, alpha = fade), packed light. */
    private static final List<BakedQuad> QUADS = new ArrayList<>();
    private static long[] positions = new long[256];
    private static int[] colors = new int[256];
    private static int[] lights = new int[256];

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
    }

    /** Every client tick while a wrench is held (WrenchSeeThrough). */
    static void tick(Minecraft minecraft, ClientLevel level) {
        int changes = PipeDataBlockEntity.clientCoverChanges();
        if (changes != seenChanges || level != builtLevel) {
            seenChanges = changes;
            dirty = true;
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
                            float shade = level.cardinalLighting().byFace(quad.direction());
                            rgb = (int) ((rgb >> 16 & 255) * shade) << 16 | (int) ((rgb >> 8 & 255) * shade) << 8
                                    | (int) ((rgb & 255) * shade);
                        }
                        add(pos, quad, alpha << 24 | rgb, light);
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

    private static void add(BlockPos pos, BakedQuad quad, int color, int light) {
        int i = QUADS.size();
        if (i == positions.length) {
            positions = java.util.Arrays.copyOf(positions, i * 2);
            colors = java.util.Arrays.copyOf(colors, i * 2);
            lights = java.util.Arrays.copyOf(lights, i * 2);
        }
        QUADS.add(quad);
        positions[i] = pos.asLong();
        colors[i] = color;
        lights[i] = light;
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
            pose.translate((float) (BlockPos.getX(at) - camera.x), (float) (BlockPos.getY(at) - camera.y),
                    (float) (BlockPos.getZ(at) - camera.z));
            INSTANCE.setColor(colors[i]);
            INSTANCE.setLightCoords(lights[i]);
            out.putBakedQuad(pose.last(), QUADS.get(i), INSTANCE);
            pose.popPose();
        }
    }

}
