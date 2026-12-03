package com.daisychain.item;

import com.daisychain.registry.ModItems;
import com.daisychain.registry.ModRecipes;
import com.mojang.serialization.MapCodec;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.Tags;

import javax.annotation.Nullable;

/**
 * Step 125: shapeless, any grid. One block that can be a cover (FacadeItem.canCover) + one item pipe = facades of that
 * block. The block is read from the grid, so this is a special recipe (data/daisychain/recipe/facade.json only names
 * the type). Step 134: a plain (colorless) glass pane instead of a block makes transparent facades, unless the server
 * config turns them off.
 */
public final class FacadeRecipe extends CustomRecipe {
    /** Facades per craft: 8 (zerobit, 2026-11-14). */
    public static final int COUNT = 8;

    /** 26.1 port: the recipe holds no data, so one instance and unit codecs (like vanilla's RepairItemRecipe). */
    public static final FacadeRecipe INSTANCE = new FacadeRecipe();
    public static final MapCodec<FacadeRecipe> MAP_CODEC = MapCodec.unit(INSTANCE);
    public static final StreamCodec<RegistryFriendlyByteBuf, FacadeRecipe> STREAM_CODEC = StreamCodec.unit(INSTANCE);

    private FacadeRecipe() {
    }

    @Override
    public boolean matches(CraftingInput input, Level level) {
        return coverIn(input) != null;
    }

    @Override
    public ItemStack assemble(CraftingInput input) {
        BlockState cover = coverIn(input);
        return cover == null ? ItemStack.EMPTY : FacadeItem.of(cover, COUNT);
    }

    /** The cover block if the grid holds exactly one item pipe and one block that can be a cover; else null. */
    @Nullable
    private static BlockState coverIn(CraftingInput input) {
        if (input.ingredientCount() != 2) {
            return null;
        }
        boolean pipe = false;
        BlockState cover = null;
        for (int i = 0; i < input.size(); i++) {
            ItemStack stack = input.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            if (!pipe && stack.is(ModItems.ITEM_PIPE.get())) {
                pipe = true;
            } else if (cover == null) {
                cover = stack.is(Tags.Items.GLASS_PANES_COLORLESS) ? FacadeItem.transparentCover()
                        : FacadeItem.coverFor(stack);
                if (cover == null || !FacadeItem.canCover(cover)) {
                    return null; // not a cover block, or transparent facades turned off
                }
            } else {
                return null;
            }
        }
        return pipe ? cover : null;
    }

    @Override
    public RecipeSerializer<FacadeRecipe> getSerializer() {
        return ModRecipes.FACADE.get();
    }
}
