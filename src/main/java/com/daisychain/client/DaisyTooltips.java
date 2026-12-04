package com.daisychain.client;

import com.daisychain.Daisychain;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderTooltipEvent;

/**
 * Step 47b: tooltips on Daisychain's side settings screen use the spec's colors (tooltip background #08090B, border
 * #3A3D46) instead of vanilla's purple frame, so they match the flat panels. Other screens keep vanilla tooltips.
 * 26.1 draws tooltips from nine-slice sprites, so the colors live in tooltip/pull_side_background.png and
 * tooltip/pull_side_frame.png and this swaps in that style (RenderTooltipEvent.Texture). Client only.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class DaisyTooltips {
    private static final Identifier STYLE = Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "pull_side");

    private DaisyTooltips() {
    }

    @SubscribeEvent
    public static void onTooltipTexture(RenderTooltipEvent.Texture event) {
        if (Minecraft.getInstance().screen instanceof PullSideScreen) {
            event.setTexture(STYLE);
        }
    }
}
