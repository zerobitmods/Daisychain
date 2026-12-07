package com.daisychain.item;

import com.daisychain.filter.MissingGhost;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;

import java.util.List;

/**
 * Step 209: stands for a filter entry whose item can't be read any more (see MissingGhost). Not in the creative tab and
 * can't be crafted; shows Minecraft's barrier icon.
 */
public final class MissingGhostItem extends Item {
    public MissingGhostItem(Properties properties) {
        super(properties);
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.literal(MissingGhost.idOf(stack)).withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.daisychain.missing").withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.daisychain.missing.remove").withStyle(ChatFormatting.DARK_GRAY));
    }
}
