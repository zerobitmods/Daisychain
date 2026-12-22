package com.daisychain.client;

import com.daisychain.block.BasePipeBlock;
import net.minecraft.client.Minecraft;
import com.daisychain.item.FacadeItem;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.Daisychain;
import com.daisychain.block.CoverShape;
import com.daisychain.block.EnergyPipeBlock;
import com.daisychain.block.SideState;
import com.daisychain.config.DaisychainClientConfig;
import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.BlockModelRotation;
import net.minecraft.client.resources.model.ModelBaker;
import net.minecraft.client.resources.model.SimpleModelWrapper;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.DynamicBlockStateModel;
import net.neoforged.neoforge.client.model.block.CustomUnbakedBlockStateModel;

import net.minecraft.world.level.LightLayer;

import org.joml.Vector3f;

import org.joml.Vector3fc;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 26.1 port (step P16): the in-world pipe look on 26.1's block model system, which replaced BakedModel. Same parts and
 * the same rules as 1.21.1's PipeBakedModel (steps 42, 55, 128, 146, 154, 164): a core face toward every side without an
 * arm, an arm per connected side (link, insert, pull, or the dead-end / lone / capped variants), plugs where arms at
 * right angles meet, glowing energy lines and lit redstone lines.
 * <p>
 * The blockstate files name this model ({@code "type": "daisychain:pipe"}). 26.1 hands the model the level and position
 * while a chunk section is built, so the insert and capped sides are read from the neighbours right here instead of from
 * the block entity's model data. Quads are put together once per (block state, insert sides, capped sides, glow) and kept.
 * <p>
 * Mixed sides reuse the tinted Extract arm in both the ordinary and wrench views. The mixed mask is part of
 * each cache key because changing a channel can change the collar without changing the block state.
 */
public final class PipeBlockModel implements DynamicBlockStateModel {
    static final int LINK = 0;
    static final int INSERT = 1;
    static final int PULL = 2;
    /** Step 146: a pipe with exactly one connection, to another pipe, uses its own arm (a longer end block). */
    static final int END = 3;
    /** Step 146: a pull side on a pipe that would be a straight dead end without it. */
    static final int PULL_END = 4;
    static final int INSERT_END = 5;
    /** Step 146: the block side of a pipe with no other connection (draws the whole pipe). */
    static final int PULL_LONE = 6;
    static final int INSERT_LONE = 7;
    /** Step 146: the arm toward a covered pipe (step 128's end cap). */
    static final int CAP = 8;
    /** Core face variants per side (see coreMask). */
    static final int CORE_MASKS = 32;
    private static final Direction[] DIRECTIONS = Direction.values();
    /** For each side, the four perpendicular sides in ascending get3DDataValue order (scripts/pipe_models.py's order). */
    private static final int[][] PERPENDICULAR = new int[6][4];

    static {
        for (int side = 0; side < 6; side++) {
            int n = 0;
            for (int other = 0; other < 6; other++) {
                if (other / 2 != side / 2) {
                    PERPENDICULAR[side][n++] = other;
                }
            }
        }
    }

    private final BlockStateModelPart node;
    /** Core faces [side][mask]. */
    private final BlockStateModelPart[][] cores;
    /** Arms [LINK .. CAP][side]. */
    private final BlockStateModelPart[][] pieces;
    /** Step 146: [a][b], a < b at right angles: closes the grooves where arms a and b meet at the core. */
    private final BlockStateModelPart[][] plugs;
    /** Step 146: drawn only when all six sides are connected. */
    private final BlockStateModelPart coreAll;
    /** Step 151: break and hit particles show the pipe's body texture. */
    private final Material.Baked particle;
    @BakedQuad.MaterialFlags
    private final int materialFlags;
    /** Built pipes by (state id << 19 | mixed << 13 | glow << 12 | capped sides << 6 | insert sides). */
    private final ConcurrentHashMap<Long, Part> cache = new ConcurrentHashMap<>();

    private PipeBlockModel(BlockStateModelPart node, BlockStateModelPart[][] cores, BlockStateModelPart[][] pieces,
                           BlockStateModelPart[][] plugs, BlockStateModelPart coreAll, Material.Baked particle) {
        this.node = node;
        this.cores = cores;
        this.pieces = pieces;
        this.plugs = plugs;
        this.coreAll = coreAll;
        this.particle = particle;
        int flags = node.materialFlags() | coreAll.materialFlags();
        for (BlockStateModelPart[] row : cores) {
            for (BlockStateModelPart part : row) {
                flags |= part.materialFlags();
            }
        }
        for (BlockStateModelPart[] row : pieces) {
            for (BlockStateModelPart part : row) {
                flags |= part.materialFlags();
            }
        }
        this.materialFlags = flags;
    }

    /** Which of the four sides around this side have arms (see PERPENDICULAR); bit 4 = the opposite side has one. */
    static int coreMask(int side, int connected) {
        int mask = 0;
        for (int b = 0; b < 4; b++) {
            if ((connected & (1 << PERPENDICULAR[side][b])) != 0) {
                mask |= 1 << b;
            }
        }
        if ((connected & (1 << (side ^ 1))) != 0) {
            mask |= 1 << 4;
        }
        return mask;
    }

    @Override
    public void collectParts(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random,
                             List<BlockStateModelPart> parts) {
        if (!(state.getBlock() instanceof BasePipeBlock)) {
            parts.add(node);
            return;
        }
        BlockState cover = coverOf(level, pos, state);
        int mixed = mixedSides(level, pos, state);
        boolean glow = DaisychainClientConfig.energyGlow();
        if (cover != null && WrenchSeeThrough.drawSeeThrough(pos)) {
            // Step 129: wrench in hand: the pipe inside (no end caps; covered neighbors show their pipe too). The
            // faded cover on top is drawn by the overlay, not in the chunk mesh (step 129c).
            int light = state.getValue(BasePipeBlock.COVER) == CoverShape.SOLID ? lightFloor(level, pos) : 0;
            parts.add(seeThroughPart(state, sideBits(level, pos, state) & 0b111111, continuingSides(level, pos, state),
                    mixed, glow, light));
            return;
        }
        if (cover != null && addCover(level, pos, cover, random, parts)) {
            return;
        }
        int sides = sideBits(level, pos, state);
        if (sides >>> 6 != 0 && WrenchSeeThrough.drawSeeThrough(pos)) {
            // Step 146: wrench in hand, so the covered neighbor shows its pipe; a cap would be a wall across the joint.
            // drawSeeThrough records the section, so it's redrawn with its caps when the wrench goes away.
            sides &= 0b111111;
        }
        parts.add(plainPart(state, sides, mixed, glow));
    }

    /**
     * For the 3D view of the Pipe sides screen: the pipe as the world draws it, but without its cover (opened with an
     * empty hand, a covered pipe would only show a plain block) and without end caps toward covered neighbors: the view
     * draws those uncovered too, so a cap would be a wall across the joint.
     */
    BlockStateModelPart previewPart(BlockAndTintGetter level, BlockPos pos, BlockState state) {
        return plainPart(state, sideBits(level, pos, state) & 0b111111, mixedSides(level, pos, state),
                DaisychainClientConfig.energyGlow());
    }

    private static int mixedSides(BlockAndTintGetter level, BlockPos pos, BlockState state) {
        Integer mask = state.getValue(BasePipeBlock.HAS_DATA)
                ? level.getModelData(pos).get(PipeDataBlockEntity.MIXED_MODEL) : null;
        return mask == null ? 0 : mask & 63;
    }

    /** The pipe itself: sides as in {@link #sideBits}. */
    private Part plainPart(BlockState state, int sides, int mixed, boolean glow) {
        long key = ((long) Block.getId(state) << 19) | (long) mixed << 13 | (glow ? 1L << 12 : 0L) | sides;
        Part part = cache.get(key);
        if (part == null) {
            part = build(state, sides & 0b111111, sides >>> 6, mixed, glow);
            Part earlier = cache.putIfAbsent(key, part);
            if (earlier != null) {
                part = earlier;
            }
        }
        return part;
    }

    /**
     * Insert sides (bits 0-5) and end-capped link sides (bits 6-11, step 128): read from the neighbours, as 1.21.1 did
     * in getModelData.
     */
    private static int sideBits(BlockAndTintGetter level, BlockPos pos, BlockState state) {
        if (level == BlockAndTintGetter.EMPTY) {
            // Step P35b: a pipe drawn outside any world (the colour screen's preview) has no neighbours to read; every
            // arm would count as an insert side and grow a ring. Plain linked arms, as 1.21.1 drew it.
            return 0;
        }
        int bits = 0;
        BlockPos.MutableBlockPos next = new BlockPos.MutableBlockPos();
        for (Direction direction : DIRECTIONS) {
            SideState sideState = state.getValue(BasePipeBlock.propertyFor(direction));
            if (sideState == SideState.NONE) {
                continue;
            }
            BlockState neighbor = level.getBlockState(next.setWithOffset(pos, direction));
            // Step 161: only a pipe this one links with; a redstone pipe's output arm toward another pipe type is
            // drawn as an insert side.
            if (BasePipeBlock.sameNetwork(neighbor.getBlock(), state.getBlock())) {
                // Step 128: a covered neighbour draws only its cover, so this arm's end would be open; cap it (not
                // pull arms, they have their own cap; step 146: not when this pipe is covered too).
                if (neighbor.getValue(BasePipeBlock.COVER) != CoverShape.NONE
                        && state.getValue(BasePipeBlock.COVER) == CoverShape.NONE && sideState != SideState.EXTRACT) {
                    bits |= 1 << (6 + direction.get3DDataValue());
                }
                continue;
            }
            if (sideState == SideState.CONNECTED && neighbor.getBlock() != state.getBlock()) {
                bits |= 1 << direction.get3DDataValue();
            }
        }
        return bits;
    }

    @SuppressWarnings("unchecked")
    private Part build(BlockState state, int insert, int capped, int mixed, boolean glow) {
        boolean energy = EnergyPipeBlock.tierOf(state.getBlock()) >= 0;
        // Step 164: a powered redstone pipe's line and rings glow, always.
        boolean redstoneLit = state.getBlock() instanceof com.daisychain.block.RedstonePipeBlock
                && state.getValue(com.daisychain.block.RedstonePipeBlock.POWERED);
        int connected = 0;
        int pull = 0;
        for (Direction direction : DIRECTIONS) {
            SideState sideState = state.getValue(BasePipeBlock.propertyFor(direction));
            int bit = 1 << direction.get3DDataValue();
            if (sideState != SideState.NONE) {
                connected |= bit;
            }
            if (sideState == SideState.EXTRACT) {
                pull |= bit;
            }
        }
        // Step 146: a pipe that would be a dead end (or a lone pipe) without its one block side: that side's
        // *_END / *_LONE piece draws the whole full block, so no core faces are drawn.
        int endSide = -1;
        for (int side = 0; side < 6; side++) {
            int bit = 1 << side;
            int rest = connected & ~bit;
            if ((connected & bit) != 0 && ((pull | insert) & bit) != 0 && (rest == 0 || rest == (1 << (side ^ 1)))) {
                endSide = endSide == -1 ? side : -2; // two such sides (a pipe between two blocks): neither
            }
        }
        List<BlockStateModelPart> used = new ArrayList<>(19);
        // End and lone pieces can omit core faces, so list indices are not side indices.
        Direction[] collars = mixed == 0 ? null : new Direction[6];
        for (int side = 0; side < 6; side++) {
            int bit = 1 << side;
            if ((connected & bit) != 0) {
                int kind = (pull & bit) != 0 ? PULL : (insert & bit) != 0 ? INSERT : LINK;
                if (kind == LINK && Integer.bitCount(connected) == 1) {
                    kind = END;
                } else if (side == endSide) {
                    boolean lone = connected == bit;
                    kind = kind == PULL ? (lone ? PULL_LONE : PULL_END) : (lone ? INSERT_LONE : INSERT_END);
                }
                if ((capped & ~pull & bit) != 0 && (kind == LINK || kind == END)) {
                    kind = CAP; // step 146: ends here like a dead end (covered neighbour)
                }
                if ((mixed & pull & bit) != 0) collars[used.size()] = DIRECTIONS[side];
                used.add(pieces[kind][side]);
            } else if (endSide < 0) {
                used.add(cores[side][coreMask(side, connected)]);
            }
        }
        for (int a = 0; a < 6; a++) {
            for (int b = a + 1; b < 6; b++) {
                if (a / 2 != b / 2 && (connected & (1 << a)) != 0 && (connected & (1 << b)) != 0) {
                    used.add(plugs[a][b]);
                }
            }
        }
        if (connected == 63) {
            used.add(coreAll);
        }
        List<BakedQuad>[] lists = new List[7];
        int flags = 0;
        for (int i = 0; i < 7; i++) {
            Direction face = i < 6 ? Direction.from3DDataValue(i) : null;
            List<BakedQuad> quads = new ArrayList<>();
            for (int j = 0; j < used.size(); j++) {
                BlockStateModelPart part = used.get(j);
                List<BakedQuad> piece = part.getQuads(face);
                if (collars != null && j < 6 && collars[j] != null) {
                    Direction outward = collars[j];
                    piece = MixedPipeQuads.step(outward, piece, face == null ? part.getQuads(outward) : List.of());
                }
                for (BakedQuad quad : piece) {
                    int tint = quad.materialInfo().tintIndex();
                    // Step 154: an energy pipe's pull and insert rings (tints 0-11) glow with its line.
                    boolean lit = glow && (tint == PipeColors.BAND_TINT || energy && tint >= 0 && tint <= 11)
                            || redstoneLit && (tint == PipeColors.LINE_TINT || tint >= 0 && tint <= 11);
                    quads.add(lit ? glowing(quad) : quad);
                }
            }
            for (BakedQuad quad : quads) {
                flags |= quad.materialInfo().flags();
            }
            lists[i] = List.copyOf(quads);
        }
        return new Part(lists, particle, flags);
    }

    /**
     * Step 86: the energy stripe glows: full light (lit in the dark, but lights nothing around it), no shading by face
     * direction and no ambient occlusion.
     */
    // ---------------------------------------------------------------- covers (step 126, 26.1 step P19)

    /**
     * Step 129: added to the tint index of tinted cover quads (grass, leaves), so they don't collide with the pipe's
     * own tint indexes (0-15). 26.1: a block's tint sources are a list indexed by tint index, so the offset is small
     * (PipeColors registers the cover's 16 after the pipe's 16); a cover quad with a tint index of 16 or more is drawn
     * untinted.
     */
    static final int COVER_TINT_OFFSET = 16;
    static final int COVER_TINTS = 16;
    /** Step 129: how opaque a cover is while a wrench is held (0-255; 102 = 40%). Drawn by WrenchCoverOverlay. */
    static final int FADE_ALPHA = 102;
    /** Step 135: the transparent cover's hologram while a wrench is held (half see-through, full-bright). */
    static final int HOLOGRAM_ALPHA = 128;
    /** Step 126: a broken cover model was logged already. */
    private static volatile boolean warnedAboutCover;

    /**
     * The cover a pipe is wearing, from its block entity's model data (PipeDataBlockEntity.getModelData), or null.
     * Step 126b: only while the pipe has its data block; when the last setting comes off, the block entity goes away
     * and stale model data must not keep the cover drawn.
     */
    @Nullable
    static BlockState coverOf(BlockAndTintGetter level, BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof BasePipeBlock) || !state.getValue(BasePipeBlock.HAS_DATA)
                || state.getValue(BasePipeBlock.COVER) == CoverShape.NONE) {
            return null;
        }
        return level.getModelData(pos).get(PipeDataBlockEntity.COVER_MODEL);
    }

    /**
     * Step 126: a covered pipe draws its cover block's own model (its parts carry their own render layers and ambient
     * occlusion). Step 134: the transparent cover draws nothing (until the wrench see-through step). Step 135: faces
     * toward a neighbor pipe wearing the same cover are skipped. Returns false if the cover model threw; the pipe is
     * then drawn plain and the error logged once.
     */
    private static boolean addCover(BlockAndTintGetter level, BlockPos pos, BlockState cover, RandomSource random,
                                    List<BlockStateModelPart> parts) {
        if (FacadeItem.isTransparent(cover)) {
            return true;
        }
        int same = sameCoverSides(level, pos, cover);
        List<BlockStateModelPart> coverParts = new ArrayList<>();
        try {
            Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(cover)
                    .collectParts(level, pos, cover, random, coverParts);
        } catch (RuntimeException e) {
            warnCover(cover, e);
            return false;
        }
        for (BlockStateModelPart part : coverParts) {
            parts.add(new CoverPart(part, same));
        }
        return true;
    }

    static void warnCover(BlockState cover, RuntimeException e) {
        if (!warnedAboutCover) {
            warnedAboutCover = true;
            Daisychain.LOGGER.warn("Daisychain: the model of cover {} failed, drawing the plain pipe instead", cover, e);
        }
    }

    /**
     * Step 135: the sides whose neighbor is a pipe wearing this same cover. Reads the neighbors' model data (safe on the
     * meshing thread). A neighbor's cover changing re-meshes this section too.
     */
    static int sameCoverSides(BlockAndTintGetter level, BlockPos pos, BlockState cover) {
        BlockPos.MutableBlockPos next = new BlockPos.MutableBlockPos();
        int sides = 0;
        for (Direction direction : Direction.values()) {
            next.setWithOffset(pos, direction);
            if (coverOf(level, next, level.getBlockState(next)) == cover) {
                sides |= 1 << direction.get3DDataValue();
            }
        }
        return sides;
    }

    /** Step 129: tinted cover quads get COVER_TINT_OFFSET (allocates only when a tinted quad is there). */
    private static List<BakedQuad> withCoverTints(List<BakedQuad> quads) {
        List<BakedQuad> tinted = null;
        for (int i = 0; i < quads.size(); i++) {
            BakedQuad quad = quads.get(i);
            int index = quad.materialInfo().tintIndex();
            if (index < 0) {
                continue;
            }
            if (tinted == null) {
                tinted = new ArrayList<>(quads);
            }
            BakedQuad.MaterialInfo info = quad.materialInfo();
            BakedQuad.MaterialInfo moved = new BakedQuad.MaterialInfo(info.sprite(), info.layer(),
                    info.itemRenderType(), index < COVER_TINTS ? index + COVER_TINT_OFFSET : -1, info.shade(),
                    info.lightEmission(), info.ambientOcclusion());
            tinted.set(i, new BakedQuad(quad.position0(), quad.position1(), quad.position2(), quad.position3(),
                    quad.packedUV0(), quad.packedUV1(), quad.packedUV2(), quad.packedUV3(), quad.direction(), moved,
                    quad.bakedNormals(), quad.bakedColors()));
        }
        return tinted == null ? quads : tinted;
    }

    /** One part of the cover's model, minus the faces shared with a same-cover neighbor, tints moved up. */
    private record CoverPart(BlockStateModelPart part, int same) implements BlockStateModelPart {
        @Override
        public List<BakedQuad> getQuads(@Nullable Direction direction) {
            if (direction != null && (same & (1 << direction.get3DDataValue())) != 0) {
                return List.of();
            }
            return withCoverTints(part.getQuads(direction));
        }

        @Override
        public boolean useAmbientOcclusion() {
            return part.useAmbientOcclusion();
        }

        @Override
        public net.minecraft.util.TriState ambientOcclusion() {
            return part.ambientOcclusion();
        }

        @Override
        public Material.Baked particleMaterial() {
            return part.particleMaterial();
        }

        @Override
        public int materialFlags() {
            return part.materialFlags();
        }
    }

    // ---------------------------------------------------------------- wrench see-through (step 129, 26.1 step P20)

    /** Step 129: pipe faces on the block surface sit this far inside, so they don't flicker against the faded cover. */
    static final float EDGE_INSET = 1.0F / 128.0F;
    /** Step 129: see-through pipe parts by (state id << 20 | light floor << 12 | insert sides, top bit = glow). */
    private final ConcurrentHashMap<Long, Part> seeThroughCache = new ConcurrentHashMap<>();
    /** WrenchSeeThrough.generation() when seeThroughCache was last cleared. */
    private volatile int seeThroughGeneration;

    /** Step 129: the pipe inside a see-through cover. Cached until the wrench goes away. */
    private Part seeThroughPart(BlockState state, int insert, int continuing, int mixed, boolean glow, int light) {
        int generation = WrenchSeeThrough.generation();
        if (generation != seeThroughGeneration) {
            seeThroughCache.clear();
            seeThroughGeneration = generation;
        }
        long key = ((long) Block.getId(state) << 26) | (long) mixed << 20 | (long) light << 12 | (long) continuing << 6 | insert
                | (glow ? Long.MIN_VALUE : 0L);
        Part part = seeThroughCache.get(key);
        if (part == null) {
            Part plain = build(state, insert, 0, mixed, glow);
            @SuppressWarnings("unchecked")
            List<BakedQuad>[] lists = new List[plain.lists().length];
            for (int i = 0; i < lists.length; i++) {
                List<BakedQuad> quads = new ArrayList<>(plain.lists()[i].size());
                for (BakedQuad quad : plain.lists()[i]) {
                    quads.add(withLightFloor(insetFromSurface(quad, continuing), light));
                }
                lists[i] = quads;
            }
            part = new Part(lists, plain.particle(), plain.flags());
            Part earlier = seeThroughCache.putIfAbsent(key, part);
            if (earlier != null) {
                part = earlier;
            }
        }
        return part;
    }

    /**
     * Step 129: the brightest block or sky light of the six neighbors (0-15). An opaque cover blocks light, so its own
     * spot is dark. 26.1: quads carry no baked light any more, so the floor goes in as light emission (block light);
     * it doesn't dim at night like sky light did, which is fine for a view that's only up while a wrench is held.
     */
    private static int lightFloor(BlockAndTintGetter level, BlockPos pos) {
        BlockPos.MutableBlockPos next = new BlockPos.MutableBlockPos();
        int light = 0;
        for (Direction direction : Direction.values()) {
            next.setWithOffset(pos, direction);
            light = Math.max(light, Math.max(level.getBrightness(LightLayer.BLOCK, next),
                    level.getBrightness(LightLayer.SKY, next)));
        }
        return light;
    }

    private static BakedQuad withLightFloor(BakedQuad quad, int light) {
        BakedQuad.MaterialInfo info = quad.materialInfo();
        if (info.lightEmission() >= light) {
            return quad;
        }
        BakedQuad.MaterialInfo lit = new BakedQuad.MaterialInfo(info.sprite(), info.layer(), info.itemRenderType(),
                info.tintIndex(), info.shade(), light, info.ambientOcclusion());
        return new BakedQuad(quad.position0(), quad.position1(), quad.position2(), quad.position3(), quad.packedUV0(),
                quad.packedUV1(), quad.packedUV2(), quad.packedUV3(), quad.direction(), lit, quad.bakedNormals(),
                quad.bakedColors());
    }

    /**
     * Step P27b: the sides (bits by 3D data value) where this pipe's geometry carries on into a pipe it links with.
     * The see-through pipe and its wrench outline stay EDGE_INSET inside the block surface on every other side.
     */
    static int continuingSides(BlockGetter level, BlockPos pos, BlockState state) {
        int bits = 0;
        BlockPos.MutableBlockPos next = new BlockPos.MutableBlockPos();
        for (Direction direction : DIRECTIONS) {
            if (state.getValue(BasePipeBlock.propertyFor(direction)) != SideState.NONE && BasePipeBlock.sameNetwork(
                    level.getBlockState(next.setWithOffset(pos, direction)).getBlock(), state.getBlock())) {
                bits |= 1 << direction.get3DDataValue();
            }
        }
        return bits;
    }

    /** Step P27b: the lowest / highest coordinate the see-through pipe reaches along an axis (0 X, 1 Y, 2 Z). */
    static float insetLow(int axis, int continuing) {
        return (continuing & 1 << side(axis, false)) != 0 ? 0.0F : EDGE_INSET;
    }

    static float insetHigh(int axis, int continuing) {
        return (continuing & 1 << side(axis, true)) != 0 ? 1.0F : 1.0F - EDGE_INSET;
    }

    private static int side(int axis, boolean positive) {
        return Direction.fromAxisAndDirection(Direction.Axis.values()[axis],
                positive ? Direction.AxisDirection.POSITIVE : Direction.AxisDirection.NEGATIVE).get3DDataValue();
    }

    /**
     * Step 129: the see-through pipe stays EDGE_INSET inside the block surface where it ends, so its faces there don't
     * flicker against the faded cover. Step P27b: every corner is clamped into that box (1.21.1 moved only the faces
     * lying on the surface, so a pull cap's sides still reached the surface past its moved end), except on sides
     * where the pipe carries on into the next pipe (no split at the joint). The wrench outline is clipped to the same
     * box (WrenchGhostRenderer), so the two match. Quads already inside are returned as they are.
     */
    private static BakedQuad insetFromSurface(BakedQuad quad, int continuing) {
        Vector3fc[] corners = {quad.position0(), quad.position1(), quad.position2(), quad.position3()};
        float[] low = new float[3];
        float[] high = new float[3];
        for (int axis = 0; axis < 3; axis++) {
            low[axis] = insetLow(axis, continuing);
            high[axis] = insetHigh(axis, continuing);
        }
        boolean inside = true;
        for (Vector3fc corner : corners) {
            for (int axis = 0; axis < 3; axis++) {
                float value = corner.get(axis);
                if (value < low[axis] || value > high[axis]) {
                    inside = false;
                }
            }
        }
        if (inside) {
            return quad;
        }
        Vector3f[] moved = new Vector3f[4];
        for (int i = 0; i < 4; i++) {
            moved[i] = new Vector3f(corners[i]);
            for (int axis = 0; axis < 3; axis++) {
                moved[i].setComponent(axis, Math.clamp(moved[i].get(axis), low[axis], high[axis]));
            }
        }
        return new BakedQuad(moved[0], moved[1], moved[2], moved[3], quad.packedUV0(), quad.packedUV1(),
                quad.packedUV2(), quad.packedUV3(), quad.direction(), quad.materialInfo(), quad.bakedNormals(),
                quad.bakedColors());
    }

    private static BakedQuad glowing(BakedQuad quad) {
        BakedQuad.MaterialInfo info = quad.materialInfo();
        BakedQuad.MaterialInfo lit = new BakedQuad.MaterialInfo(info.sprite(), info.layer(), info.itemRenderType(),
                info.tintIndex(), false, 15, false);
        return new BakedQuad(quad.position0(), quad.position1(), quad.position2(), quad.position3(), quad.packedUV0(),
                quad.packedUV1(), quad.packedUV2(), quad.packedUV3(), quad.direction(), lit, quad.bakedNormals(),
                quad.bakedColors());
    }

    @Override
    public Material.Baked particleMaterial() {
        return particle;
    }

    /** Step 126: a covered pipe breaks into its cover's bits. */
    @Override
    public Material.Baked particleMaterial(BlockAndTintGetter level, BlockPos pos, BlockState state) {
        BlockState cover = coverOf(level, pos, state);
        if (cover != null && !FacadeItem.isTransparent(cover)) {
            try {
                return Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(cover)
                        .particleMaterial(level, pos, cover);
            } catch (RuntimeException e) {
                warnCover(cover, e);
            }
        }
        return particle;
    }

    /** A covered pipe has its cover's flags too (a glass cover is translucent). */
    @Override
    public int materialFlags(BlockAndTintGetter level, BlockPos pos, BlockState state) {
        BlockState cover = coverOf(level, pos, state);
        if (cover == null) {
            return materialFlags;
        }
        try {
            return materialFlags | Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(cover)
                    .materialFlags(level, pos, cover);
        } catch (RuntimeException e) {
            warnCover(cover, e);
            return materialFlags;
        }
    }

    @Override
    @BakedQuad.MaterialFlags
    public int materialFlags() {
        return materialFlags;
    }

    /** One built pipe: quads per face direction (index 6: not culled). */
    private record Part(List<BakedQuad>[] lists, Material.Baked particle, @BakedQuad.MaterialFlags int flags)
            implements BlockStateModelPart {
        @Override
        public List<BakedQuad> getQuads(@Nullable Direction direction) {
            return lists[direction == null ? 6 : direction.get3DDataValue()];
        }

        @Override
        public boolean useAmbientOcclusion() {
            return true;
        }

        @Override
        public Material.Baked particleMaterial() {
            return particle;
        }

        @Override
        public int materialFlags() {
            return flags;
        }
    }

    /** The blockstate side: {@code {"type": "daisychain:pipe", "pipe": "item"}} (item, fluid, energy or universal parts). */
    public record Unbaked(String pipe) implements CustomUnbakedBlockStateModel {
        public static final MapCodec<Unbaked> MAP_CODEC = RecordCodecBuilder.mapCodec(instance -> instance.group(
                Codec.STRING.fieldOf("pipe").forGetter(Unbaked::pipe)).apply(instance, Unbaked::new));

        @Override
        public MapCodec<? extends CustomUnbakedBlockStateModel> codec() {
            return MAP_CODEC;
        }

        @Override
        public void resolveDependencies(Resolver resolver) {
            PipeModels.forEachPart(pipe, resolver::markDependency);
        }

        @Override
        public PipeBlockModel bake(ModelBaker baker) {
            BlockStateModelPart node = part(baker, "node");
            BlockStateModelPart coreAll = part(baker, "core_all");
            BlockStateModelPart[][] cores = new BlockStateModelPart[6][CORE_MASKS];
            BlockStateModelPart[][] pieces = new BlockStateModelPart[PipeModels.PIECES.length][6];
            BlockStateModelPart[][] plugs = new BlockStateModelPart[6][6];
            for (int side = 0; side < 6; side++) {
                for (int mask = 0; mask < CORE_MASKS; mask++) {
                    cores[side][mask] = part(baker, PipeModels.coreName(side, mask));
                }
                for (int other = side + 1; other < 6; other++) {
                    if (other / 2 != side / 2) {
                        plugs[side][other] = part(baker, PipeModels.plugName(side, other));
                    }
                }
            }
            for (int p = 0; p < PipeModels.PIECES.length; p++) {
                for (int side = 0; side < 6; side++) {
                    pieces[p][side] = part(baker, PipeModels.PIECES[p] + "_" + PipeModels.sideName(side));
                }
            }
            Identifier body = Identifier.fromNamespaceAndPath(com.daisychain.Daisychain.MOD_ID,
                    "block/" + pipe + "_pipe_straight");
            Material.Baked particle = baker.materials().get(new Material(body), () -> "daisychain pipe particle " + pipe);
            return new PipeBlockModel(node, cores, pieces, plugs, coreAll, particle);
        }

        private BlockStateModelPart part(ModelBaker baker, String name) {
            return SimpleModelWrapper.bake(baker, PipeModels.partId(pipe, name), BlockModelRotation.IDENTITY);
        }
    }
}
