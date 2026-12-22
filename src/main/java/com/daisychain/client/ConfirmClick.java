package com.daisychain.client;

/**
 * A key that asks once more (Clear filter, Del on a channel). The first click arms it; a second one within 3 seconds
 * confirms. The key changes its text in place, so a second click right after the first is ignored: otherwise one
 * double-click confirms itself before the player has seen the question. No game classes, so a server test can check it.
 */
public final class ConfirmClick {
    /** How long the key stays armed, in ticks. */
    public static final int ARMED_TICKS = 60;
    /** How long an armed key ignores clicks, in ticks (longer than a double-click). */
    public static final int IGNORE_TICKS = 8;
    /** Ticks left in which a click confirms (0 = not armed). */
    private int left;

    public boolean armed() {
        return left > 0;
    }

    /** The key was clicked. True if this click confirms. */
    public boolean click() {
        if (left <= 0) {
            left = ARMED_TICKS;
            return false;
        }
        if (left > ARMED_TICKS - IGNORE_TICKS) {
            return false;
        }
        left = 0;
        return true;
    }

    public void disarm() {
        left = 0;
    }

    public void tick() {
        if (left > 0) {
            left--;
        }
    }
}
