package com.daisychain.compat.ultimine;

import dev.ftb.mods.ftbultimine.api.neoforge.FTBUltimineEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Step 98 (zerobit): optional FTB Ultimine add-on. Only loaded when Ultimine is installed and new enough to have its
 * right-click API (Daisychain checks both before touching this class), so Ultimine is never required.
 */
public final class UltimineCompat {
    /** Ultimine's mod id. */
    public static final String MOD_ID = "ftbultimine";
    /** A class that only exists in Ultimine versions with the right-click API (1.21.1: 2101.1.2+; also in 26.1). */
    public static final String API_CLASS = "dev.ftb.mods.ftbultimine.api.rightclick.RegisterRightClickHandlerEvent";

    private UltimineCompat() {
    }

    public static void register() {
        // Step P33 (26.1): Ultimine posts its handler registration as a NeoForge event on the game bus.
        NeoForge.EVENT_BUS.addListener(FTBUltimineEvent.RegisterRightClickHandler.class,
                event -> event.getEventData().registerHandler(UltimineSwapHandler.INSTANCE));
    }
}
