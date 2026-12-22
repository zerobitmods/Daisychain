package com.daisychain.client;

import com.daisychain.Daisychain;
import com.daisychain.block.EnergyPipeBlock;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.RedstonePipeBlock;
import com.daisychain.block.PipeKind;
import com.daisychain.item.EnergyPipeItem;
import com.daisychain.registry.ModBlocks;
import com.daisychain.registry.ModItems;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import com.mojang.serialization.Codec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.color.item.ItemTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.BlockPos;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterColorHandlersEvent;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * Colors pipes by tint index. The ring behind each pull cap uses tint index = that side's
 * Direction.get3DDataValue(), the insert ring 6 + side; step 155: both in the pipe's line colour.
 * Colors are worked out when the chunk is rebuilt, never per frame, so this costs nothing while you look around.
 * Client only (registered only on the client).
 */
// Registration events are mod-bus events; FML 1.21.1 sends them to the mod bus automatically.
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class PipeColors {
    /** Upgrade colours (none, iron, gold, diamond, netherite, nether star), RGB: the Pipe sides screen's marks. */
    private static final int[] TIER_COLORS = {
            0x4A4652, // none
            0xA3A6AB, // iron
            0xC29A45, // gold
            0x5BAAA3, // diamond
            0x4E4249, // netherite
            0xDCD5E6, // nether star
    }; // step 42: design spec v10 tints

    /**
     * Step 88 (zerobit's look "D"): energy pipe colors by tier (basic, iron, gold, diamond, netherite, nether star).
     * LINE: the glowing one-pixel line down the middle (tint index 12). BODY: the tube, a dark tint of the tier color with
     * the same smooth shading as the other pipes (tint index 13; its texture is greyscale, lightest = this color). CAP:
     * the pull cap (tint index 14). Nether star's colors come from the vanilla nether star's own palette (pale cyan-grey
     * with a pale yellow centre).
     */
    private static final int[] LINE_COLORS = {0x98BEB2, 0xD6DCE4, 0xF4CA6D, 0x7BE2DB, 0xBEB7BA, 0xFDFFA8};
    private static final int[] BODY_COLORS = {0x5C736F, 0x81858D, 0x927946, 0x4A8888, 0x585159, 0x8B9598};
    private static final int[] CAP_COLORS = {0xA6D0C8, 0xE9F0FF, 0xFFDB7E, 0x86F6F6, 0xD1C9CC, 0xFBFFFF};
    /** Tint index of the energy line (0-5 are pull rings, 6-11 insert rings). */
    public static final int BAND_TINT = 12;
    /** Tint index of the energy pipe tube. */
    public static final int BODY_TINT = 13;
    /** Tint index of the energy pipe pull cap. Step 149: no model uses it any more (caps take the body tint). */
    public static final int CAP_TINT = 14;
    /**
     * Step 146: tint index of the middle line of item / fluid / universal pipes (their body uses BODY_TINT).
     * Not BAND_TINT: PipeBlockModel draws every BAND_TINT quad full-bright (the energy glow).
     */
    public static final int LINE_TINT = 15;

    /**
     * Step 161: redstone pipe colours, as tints of the item pipe's textures (tint = colour x the item slot's headroom,
     * PipeTints.tintFor): oxblood body #602C2C, dark red line #3A1210 while off. Not in the pipe colours screen.
     */
    public static final int REDSTONE_BODY_TINT = 0x823B3B;
    public static final int REDSTONE_LINE_OFF_TINT = 0x3C1311;
    /** Step 162: the line while the pipe is powered, #F53020; step 164 draws it full-bright (PipeBlockModel). */
    public static final int REDSTONE_LINE_ON_TINT = 0xFF3221;
    /**
     * Step 171: gas pipe colours (look E), as tints of the item pipe's textures like the redstone pipe's: plum body
     * #6E2E5C, pink line #F27AC4. Not in the pipe colours screen.
     */
    public static final int GAS_BODY_TINT = PipeTints.tintFor(0, false, 0x6E2E5C);
    public static final int GAS_LINE_TINT = PipeTints.tintFor(0, true, 0xF27AC4);

    private PipeColors() {
    }

    /** The colour of an upgrade level (0 = none), for the Pipe sides screen's upgrade marks. */
    public static int tierColor(int tier) {
        return tier >= 0 && tier < TIER_COLORS.length ? TIER_COLORS[tier] : TIER_COLORS[0];
    }

    private static int byTier(int[] colors, int tier) {
        return tier >= 0 && tier < colors.length ? colors[tier] : colors[0];
    }

    /** Step 84/88: the glowing line color of an energy pipe tier. */
    public static int bandColor(int tier) {
        return byTier(LINE_COLORS, tier);
    }

    /** Tint indexes the pipe models use (0-15); 26.1 takes one tint source per index, in index order. */

    /**
     * 26.1 port (step P16): one tint source per tint index. 26.1 multiplies the full ARGB colour in, so the RGB colours
     * here get an opaque alpha.
     */
    @SubscribeEvent
    public static void registerBlockColors(RegisterColorHandlersEvent.BlockTintSources event) {
        // The pipe's own tint indexes, then (step 129) the cover's, moved up by PipeBlockModel.COVER_TINT_OFFSET.
        int count = PipeBlockModel.COVER_TINT_OFFSET + PipeBlockModel.COVER_TINTS;
        List<BlockTintSource> sources = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int tintIndex = i;
            sources.add(new BlockTintSource() {
                @Override
                public int color(BlockState state) {
                    return 0xFF000000 | ringColor(state, null, null, tintIndex);
                }

                @Override
                public int colorInWorld(BlockState state, BlockAndTintGetter level, BlockPos pos) {
                    return 0xFF000000 | ringColor(state, level, pos, tintIndex);
                }
            });
        }
        event.register(sources, ModBlocks.allPipes());
    }

    /** Step 88: the tube color of an energy pipe tier. */
    public static int bodyColor(int tier) {
        return byTier(BODY_COLORS, tier);
    }

    /** Step 88: the pull cap color of an energy pipe tier. */
    public static int capColor(int tier) {
        return byTier(CAP_COLORS, tier);
    }

    /** The color of a pipe's tint index, as the world draws it (level / pos may be null: no cover colours then). */
    public static int color(BlockState state, @Nullable BlockAndTintGetter level, @Nullable BlockPos pos, int tintIndex) {
        return ringColor(state, level, pos, tintIndex);
    }

    /**
     * 26.1 port (step P16): pipe items take their colours from the "daisychain:pipe" tint source in their item model
     * files (assets/daisychain/items), one per tint index. Same colours as 1.21.1's item colour handlers (steps 146,
     * 161, 171, 88).
     */
    @SubscribeEvent
    public static void registerItemTints(RegisterColorHandlersEvent.ItemTintSources event) {
        event.register(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "pipe"), PipeItemTint.MAP_CODEC);
    }

    /** An item's colour for one tint index (-1: not tinted). */
    static int itemColor(ItemStack stack, int tintIndex) {
        if (stack.getItem() instanceof EnergyPipeItem pipe) {
            return tintIndex == BAND_TINT ? 0xFF000000 | bandColor(pipe.tier())
                    : tintIndex == BODY_TINT ? 0xFF000000 | bodyColor(pipe.tier())
                    : tintIndex == CAP_TINT ? 0xFF000000 | capColor(pipe.tier()) : -1;
        }
        if (stack.is(ModItems.REDSTONE_PIPE.get())) {
            return tintIndex == BODY_TINT ? 0xFF000000 | REDSTONE_BODY_TINT
                    : tintIndex == LINE_TINT ? 0xFF000000 | REDSTONE_LINE_OFF_TINT : -1;
        }
        if (stack.is(ModItems.GAS_PIPE.get())) {
            return tintIndex == BODY_TINT ? 0xFF000000 | GAS_BODY_TINT
                    : tintIndex == LINE_TINT ? 0xFF000000 | GAS_LINE_TINT : -1;
        }
        if (!(stack.getItem() instanceof net.minecraft.world.item.BlockItem item)) {
            return -1;
        }
        int slot = PipeTints.slot(BasePipeBlock.kindOf(item.getBlock().defaultBlockState()));
        if (slot < 0) {
            return -1;
        }
        return tintIndex == BODY_TINT ? 0xFF000000 | PipeTints.body(slot)
                : tintIndex == LINE_TINT ? 0xFF000000 | PipeTints.line(slot) : -1;
    }

    /** {@code {"type": "daisychain:pipe", "index": 13}}: the pipe item's colour for that tint index. */
    public record PipeItemTint(int index) implements ItemTintSource {
        public static final MapCodec<PipeItemTint> MAP_CODEC = RecordCodecBuilder.mapCodec(instance -> instance.group(
                Codec.INT.fieldOf("index").forGetter(PipeItemTint::index)).apply(instance, PipeItemTint::new));

        @Override
        public int calculate(ItemStack stack, @Nullable ClientLevel level, @Nullable LivingEntity owner) {
            return itemColor(stack, index);
        }

        @Override
        public MapCodec<? extends ItemTintSource> type() {
            return MAP_CODEC;
        }
    }

    /** A cover whose colour source failed was logged already. Chunk building threads set it too. */
    private static volatile boolean warnedAboutCover;

    /**
     * A cover block's own colour (0xRRGGBB) for a tint index, white = untinted. A modded colour source may read its block's
     * properties from the world, but a pipe stands there: then the cover is drawn untinted. Without the catch the game
     * crashes each time it draws that chunk.
     */
    static int coverColor(BlockState cover, BlockAndTintGetter level, BlockPos pos, int tintIndex) {
        try {
            BlockTintSource source = Minecraft.getInstance().getBlockColors().getTintSource(cover, tintIndex);
            return source == null ? 0xFFFFFF : source.colorInWorld(cover, level, pos) & 0xFFFFFF;
        } catch (RuntimeException e) {
            if (!warnedAboutCover) {
                warnedAboutCover = true;
                Daisychain.LOGGER.warn("Daisychain: the colours of facade cover {} failed; it is drawn untinted", cover, e);
            }
            return 0xFFFFFF;
        }
    }

    private static int ringColor(BlockState state, @Nullable BlockAndTintGetter level, @Nullable BlockPos pos, int tintIndex) {
        if (tintIndex >= PipeBlockModel.COVER_TINT_OFFSET) {
            // Step 126/129: a cover quad's tint (grass, leaves, water...) is the cover block's own colour.
            BlockState cover = level == null || pos == null ? null : PipeBlockModel.coverOf(level, pos, state);
            return cover == null ? 0xFFFFFF : coverColor(cover, level, pos, tintIndex - PipeBlockModel.COVER_TINT_OFFSET);
        }
        if (BasePipeBlock.kindOf(state).isRedstone()) {
            // Step 161: body, line and rings (0-11, the line colour like the other pipes).
            int line = state.getValue(RedstonePipeBlock.POWERED) ? REDSTONE_LINE_ON_TINT : REDSTONE_LINE_OFF_TINT;
            return tintIndex == BODY_TINT ? REDSTONE_BODY_TINT
                    : tintIndex == LINE_TINT || tintIndex >= 0 && tintIndex <= 11 ? line : TIER_COLORS[0];
        }
        if (BasePipeBlock.kindOf(state) == PipeKind.GAS) {
            // Step 171: body, line and rings (0-11, the line colour like the other pipes).
            return tintIndex == BODY_TINT ? GAS_BODY_TINT
                    : tintIndex == LINE_TINT || tintIndex >= 0 && tintIndex <= 11 ? GAS_LINE_TINT : TIER_COLORS[0];
        }
        if (tintIndex == BODY_TINT || tintIndex == LINE_TINT) {
            int slot = PipeTints.slot(BasePipeBlock.kindOf(state));
            if (slot >= 0) {
                return tintIndex == BODY_TINT ? PipeTints.body(slot) : PipeTints.line(slot);
            }
        }
        int energyTier = EnergyPipeBlock.tierOf(state.getBlock());
        if (tintIndex == BAND_TINT) {
            return bandColor(Math.max(0, energyTier));
        }
        if (tintIndex == BODY_TINT) {
            return bodyColor(Math.max(0, energyTier));
        }
        if (tintIndex == CAP_TINT) {
            return capColor(Math.max(0, energyTier));
        }
        if (tintIndex < 0 || tintIndex > 11) {
            return TIER_COLORS[0];
        }
        // Step 155: every pull and insert ring (0-5 pull, 6-11 insert) is the pipe's line colour, as bright as the line:
        // energy pipes their tier's line colour, item / fluid / universal pipes theirs (the player's own colour too).
        // Rings no longer show upgrades (Jade and the side's screen do). Step 156: their textures are grained around
        // the line texture's brightness, so the line tint draws them as bright as the line.
        if (energyTier >= 0) {
            return bandColor(energyTier);
        }
        int slot = PipeTints.slot(BasePipeBlock.kindOf(state));
        return slot >= 0 ? PipeTints.ring(slot) : TIER_COLORS[0];
    }
}
