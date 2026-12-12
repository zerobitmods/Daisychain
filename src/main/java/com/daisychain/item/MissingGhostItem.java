package com.daisychain.item;

import com.daisychain.filter.MissingGhost;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;

import java.util.function.Consumer;

/**
 * Step P44 (port of 209): stands for a filter entry whose item can't be read any more (see MissingGhost). Not in the
 * creative tab and can't be crafted; shows Minecraft's barrier icon.
 */
public final class MissingGhostItem extends Item {
    public MissingGhostItem(Properties properties) {
        super(properties);
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, TooltipDisplay display,
                                Consumer<Component> tooltip, TooltipFlag flag) {
        tooltip.accept(Component.literal(MissingGhost.idOf(stack)).withStyle(ChatFormatting.GRAY));
        // Step P68: an entry whose item couldn't be saved is in the game; say what really happened.
        tooltip.accept(Component.translatable(MissingGhost.saveFailed(stack) ? "tooltip.daisychain.missing.save_failed"
                : "tooltip.daisychain.missing").withStyle(ChatFormatting.GRAY));
        tooltip.accept(Component.translatable("tooltip.daisychain.missing.remove").withStyle(ChatFormatting.DARK_GRAY));
    }
}
