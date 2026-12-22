package com.daisychain.network;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;

/**
 * Step F109 (port of 185, zerobit): another mod's inventory, tank or battery that throws while a pipe works with it. Such a block is
 * left alone for a while (QUARANTINE_TICKS) instead of crashing the server tick, and anything already taken out for it
 * has been put back by the caller. The first few are logged with the position, then logging stops. Chemicals have
 * their own version of this (Chemicals.handlerFailed, step 184). Server thread only.
 */
public final class HandlerFailures {
    /** How long a destination whose handler threw is skipped (10 s). */
    public static final int QUARANTINE_TICKS = 200;
    private static final int MAX_WARNINGS = 20;
    private static int warnings;

    private HandlerFailures() {
    }

    /** A destination's handler threw: skip it for QUARANTINE_TICKS (its handler lookups answer null meanwhile). */
    static void destination(ServerLevel level, PipeNetwork.Endpoint destination, String resource, RuntimeException e) {
        destination.hold(level, level.getGameTime() + QUARANTINE_TICKS);
        warn("moving " + resource + " into the block at " + destination.targetPos().toShortString(), e);
    }

    /** A transfer from a pull side threw somewhere else (the source, most likely): this run of the side is over. */
    static void side(Extractor extractor, Direction side, RuntimeException e) {
        warn("pulling from the block next to " + extractor.pos.toShortString() + " (" + side.getName() + " side)", e);
    }

    /** Step F136: a source threw while being given back what it had handed over; the rest goes to other destinations. */
    static void putBackSource(Extractor extractor, RuntimeException e) {
        warn("giving back to the block a pipe at " + extractor.pos.toShortString() + " pulled from", e);
    }

    /** A block next to a pipe threw when the pipe asked whether it takes items, fluids or energy (its arm). */
    public static void asking(BlockPos block, RuntimeException e) {
        warn("asking the block at " + block.toShortString() + " what it offers", e);
    }

    private static void warn(String what, RuntimeException e) {
        warnings++;
        if (warnings == 1) {
            // The first one with its stack trace (it may also be a Daisychain bug, which this catch would hide).
            Daisychain.LOGGER.warn("Daisychain: a block's handler threw while {}. That block is left alone for a "
                    + "while; nothing was lost and the server keeps running.", what, e);
        } else if (warnings <= MAX_WARNINGS) {
            Daisychain.LOGGER.warn("Daisychain: a block's handler threw while {} ({}). That block is left alone for a "
                    + "while; nothing was lost and the server keeps running.{}", what, e,
                    warnings == MAX_WARNINGS ? " (Not logging further handler errors.)" : "");
        }
    }
}
