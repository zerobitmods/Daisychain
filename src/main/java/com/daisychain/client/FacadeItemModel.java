package com.daisychain.client;

import com.daisychain.Daisychain;
import com.daisychain.item.FacadeItem;
import com.daisychain.registry.ModItems;
import com.google.common.base.Suppliers;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockModelRotation;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.item.CuboidItemModelWrapper;
import net.minecraft.client.renderer.item.ItemModel;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemModels;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.item.ModelRenderProperties;
import net.minecraft.client.resources.model.ModelBaker;
import net.minecraft.client.resources.model.ResolvableModel;
import net.minecraft.client.resources.model.ResolvedModel;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterItemDecorationsEvent;
import net.neoforged.neoforge.client.event.RegisterItemModelsEvent;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Facades step 2 (step 126a, zerobit's icon "D"): a facade item looks like its cover block with a pipe end showing in
 * the middle of every face (models/item/facade_pipe_ends.json over the block's own model), in the inventory and in the
 * hand. In inventory slots a small daisy in the top-right corner marks it as a facade (top-right because the stack
 * count sits bottom-right; step 126b/c: 5x5 white petals around one yellow pixel, one pixel in from the slot edges). A
 * facade with no block keeps the flat placeholder icon.
 * <p>
 * Step P28 (26.1): an item model type of its own ("daisychain:facade", items/facade.json). Two layers: the cover's
 * block quads (block atlas, its tints as the layer's tint colours) and the pipe ends (item atlas). Display settings are
 * stone's (the plain full-block ones). One cover's quads are made the first time it's drawn and kept until the next
 * resource reload (each reload bakes a new model), so drawing a facade allocates nothing. Client only.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class FacadeItemModel implements ItemModel {
    private static final Identifier TYPE = Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "facade");
    private static final Identifier PIPE_ENDS = Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "item/facade_pipe_ends");
    /** A plain full block's display settings (hand, GUI, ground). */
    private static final Identifier DISPLAY = Identifier.withDefaultNamespace("block/stone");
    private static final Identifier DAISY =
            Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "textures/gui/facade_daisy.png");
    /** A cover whose model failed: the placeholder is drawn. */
    private static final Cover BROKEN = new Cover(List.of(), new int[0], () -> new Vector3fc[0], null, false);
    private static volatile boolean warned;

    private final ItemModel placeholder;
    private final List<BakedQuad> pipeEnds;
    private final Supplier<Vector3fc[]> pipeEndsExtents;
    private final ModelRenderProperties display;
    private final Matrix4fc transformation;
    private final Map<BlockState, Cover> byCover = new ConcurrentHashMap<>();

    private FacadeItemModel(ItemModel placeholder, List<BakedQuad> pipeEnds, ModelRenderProperties display,
                            Matrix4fc transformation) {
        this.placeholder = placeholder;
        this.pipeEnds = pipeEnds;
        this.pipeEndsExtents = Suppliers.memoize(() -> CuboidItemModelWrapper.computeExtents(pipeEnds));
        this.display = display;
        this.transformation = transformation;
    }

    /** One cover's quads, tint colours (by tint index), outline points for the GUI and particle sprite. */
    private record Cover(List<BakedQuad> quads, int[] tints, Supplier<Vector3fc[]> extents,
                         Material.@Nullable Baked particle, boolean animated) {
    }

    @Override
    public void update(ItemStackRenderState output, ItemStack item, ItemModelResolver resolver,
                       ItemDisplayContext displayContext, @Nullable ClientLevel level, @Nullable ItemOwner owner,
                       int seed) {
        BlockState cover = FacadeItem.coverOf(item);
        Cover made = cover == null ? BROKEN : byCover.computeIfAbsent(cover, FacadeItemModel::combine);
        if (made == BROKEN) {
            placeholder.update(output, item, resolver, displayContext, level, owner, seed);
            return;
        }
        output.appendModelIdentityElement(this);
        output.appendModelIdentityElement(cover); // a different cover is a different picture (GUI item cache)
        ItemStackRenderState.LayerRenderState block = output.newLayer();
        block.setExtents(made.extents());
        block.setLocalTransform(transformation);
        display.applyToLayer(block, displayContext);
        if (made.particle() != null) {
            block.setParticleMaterial(made.particle());
        }
        if (made.tints().length > 0) {
            IntList tints = block.tintLayers();
            for (int tint : made.tints()) {
                tints.add(tint);
            }
        }
        block.prepareQuadList().addAll(made.quads());
        if (made.animated()) {
            output.setAnimated();
        }
        // The pipe ends are on the item atlas, the cover on the block atlas: one layer each.
        ItemStackRenderState.LayerRenderState ends = output.newLayer();
        ends.setExtents(pipeEndsExtents);
        ends.setLocalTransform(transformation);
        display.applyToLayer(ends, displayContext);
        ends.prepareQuadList().addAll(pipeEnds);
    }

    /** The cover's quads from all its parts and faces with its default tints; BROKEN if its model fails. */
    private static Cover combine(BlockState cover) {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            BlockStateModel model = minecraft.getModelManager().getBlockStateModelSet().get(cover);
            List<BlockStateModelPart> parts = new ArrayList<>();
            model.collectParts(BlockAndTintGetter.EMPTY, BlockPos.ZERO, cover, RandomSource.create(42), parts);
            List<BakedQuad> quads = new ArrayList<>();
            for (BlockStateModelPart part : parts) {
                for (Direction face : Direction.values()) {
                    quads.addAll(part.getQuads(face));
                }
                quads.addAll(part.getQuads(null));
            }
            boolean animated = false;
            for (BakedQuad quad : quads) {
                animated |= (quad.materialInfo().flags() & BakedQuad.FLAG_ANIMATED) != 0;
            }
            List<BlockTintSource> sources = minecraft.getBlockColors().getTintSources(cover);
            int[] tints = new int[sources.size()];
            for (int i = 0; i < tints.length; i++) {
                tints[i] = ARGB.opaque(sources.get(i).color(cover));
            }
            List<BakedQuad> all = List.copyOf(quads);
            return new Cover(all, tints, Suppliers.memoize(() -> CuboidItemModelWrapper.computeExtents(all)),
                    model.particleMaterial(BlockAndTintGetter.EMPTY, BlockPos.ZERO, cover), animated);
        } catch (RuntimeException e) {
            if (!warned) {
                warned = true;
                Daisychain.LOGGER.warn("Daisychain: couldn't build the facade icon for {}; showing the plain one", cover, e);
            }
            return BROKEN;
        }
    }

    /** items/facade.json: {"type": "daisychain:facade", "placeholder": (the empty facade's item model)}. */
    public record Unbaked(ItemModel.Unbaked placeholder) implements ItemModel.Unbaked {
        public static final MapCodec<Unbaked> MAP_CODEC = RecordCodecBuilder.mapCodec(i -> i.group(
                ItemModels.CODEC.fieldOf("placeholder").forGetter(Unbaked::placeholder)).apply(i, Unbaked::new));

        @Override
        public void resolveDependencies(ResolvableModel.Resolver resolver) {
            placeholder.resolveDependencies(resolver);
            resolver.markDependency(PIPE_ENDS);
            resolver.markDependency(DISPLAY);
        }

        @Override
        public ItemModel bake(ItemModel.BakingContext context, Matrix4fc transformation) {
            ModelBaker baker = context.blockModelBaker();
            ResolvedModel ends = baker.getModel(PIPE_ENDS);
            List<BakedQuad> endQuads = ends.bakeTopGeometry(ends.getTopTextureSlots(), baker, BlockModelRotation.IDENTITY)
                    .getAll();
            ResolvedModel display = baker.getModel(DISPLAY);
            return new FacadeItemModel(placeholder.bake(context, transformation), List.copyOf(endQuads),
                    ModelRenderProperties.fromResolvedModel(baker, display, display.getTopTextureSlots()), transformation);
        }

        @Override
        public MapCodec<Unbaked> type() {
            return MAP_CODEC;
        }
    }

    // ---------------------------------------------------------------- registration

    @SubscribeEvent
    public static void registerModelType(RegisterItemModelsEvent event) {
        event.register(TYPE, Unbaked.MAP_CODEC);
    }

    /** The daisy badge, inventory slots only (top-right, one pixel in, drawn after the item like the count). */
    @SubscribeEvent
    public static void registerDecorations(RegisterItemDecorationsEvent event) {
        event.register(ModItems.FACADE.get(), (graphics, font, stack, x, y) -> {
            if (FacadeItem.coverOf(stack) == null) {
                return false;
            }
            graphics.blit(DAISY, x + 10, y + 1, 0, 0, 5, 5, 16, 16); // step 126b: 5x5, one pixel in from the edges
            return false;
        });
    }
}
