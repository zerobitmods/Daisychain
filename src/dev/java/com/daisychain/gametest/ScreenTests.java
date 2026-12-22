package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.client.ConfirmClick;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** Rules and texts of the screens that can be checked on a server, without opening one. */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ScreenTests {
    private static final String EMPTY = "empty";

    private ScreenTests() {
    }

    /** Clear filter and Del: a double-click only asks, a second click a moment later confirms, and 3 seconds is the limit. */
    @GameTest(template = EMPTY)
    public static void confirmNeedsASecondLook(GameTestHelper helper) {
        ConfirmClick key = new ConfirmClick();
        helper.assertFalse(key.click(), "The first click must only ask");
        for (int tick = 0; tick < 6; tick++) { // Minecraft counts two clicks within 5 ticks (250 ms) as a double-click
            helper.assertFalse(key.click(), "A double-click confirmed itself after " + tick + " ticks");
            helper.assertTrue(key.armed(), "A click that came too soon must keep the question open");
            key.tick();
        }
        for (int tick = 6; tick < ConfirmClick.IGNORE_TICKS; tick++) {
            key.tick();
        }
        helper.assertTrue(key.click(), "The second click must confirm");
        helper.assertFalse(key.armed(), "Confirming must end the question");
        helper.assertFalse(key.click(), "The click after confirming must ask again");
        for (int tick = 0; tick < ConfirmClick.ARMED_TICKS; tick++) {
            helper.assertTrue(key.armed(), "The question went away early, after " + tick + " ticks");
            key.tick();
        }
        helper.assertFalse(key.armed(), "The question must go away by itself");
        helper.assertFalse(key.click(), "A click after the question went away must ask again");
        key.disarm();
        helper.assertFalse(key.armed(), "Leaving the page must drop the question");
        helper.succeed();
    }
}
