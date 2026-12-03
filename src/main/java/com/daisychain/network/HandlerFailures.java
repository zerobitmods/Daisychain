package com.daisychain.network;

import com.daisychain.Daisychain;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;

/**
 * Step 185 (zerobit): another mod's inventory, tank or battery that throws while a pipe works with it. Such a block is
 * left alone for a while (QUARANTINE_TICKS) instead of crashing the server tick. On 26.1 the move it threw in is
 * rolled back (or, if its commit threw, already applied and counted). The first few are logged with the position, then logging stops. Chemicals have
 * their own version of this (Chemicals.handlerFailed, step 184). Server thread only.
 */
final class HandlerFailures {
    /** How long a destination whose handler threw is skipped (10 s). */
    static final int QUARANTINE_TICKS = 200;
    private static final int MAX_WARNINGS = 20;
    private static int warnings;

    private HandlerFailures() {
    }

    /** A destination's handler threw: skip it for QUARANTINE_TICKS (its handler lookups answer null meanwhile). */
    static void destination(ServerLevel level, PipeNetwork.Endpoint destination, String resource, RuntimeException e) {
        destination.failedUntil = level.getGameTime() + QUARANTINE_TICKS;
        warn("moving " + resource + " into the block at " + destination.targetPos().toShortString(), e);
    }

    /** A transfer from a pull side threw somewhere else (the source, most likely): this run of the side is over. */
    static void side(Extractor extractor, Direction side, RuntimeException e) {
        warn("pulling from the block next to " + extractor.pos.toShortString() + " (" + side.getName() + " side)", e);
    }

    /**
     * Step P10: a commit at the end of a transfer threw (MoveBatch). The moves are applied; which block threw isn't
     * known yet, so the side now commits move by move for a while, and the next throw names the block.
     */
    static void batchCommit(Extractor extractor, Direction side, RuntimeException e) {
        warnings++;
        if (warnings == 1) {
            Daisychain.LOGGER.warn("Daisychain: a block's handler threw while finishing a transfer from the pipe at {} ({} "
                    + "side). Everything moved is where it should be; the pipe now finds out which block it was.",
                    extractor.pos.toShortString(), side.getName(), e);
        } else if (warnings <= MAX_WARNINGS) {
            Daisychain.LOGGER.warn("Daisychain: a block's handler threw while finishing a transfer from the pipe at {} ({} "
                    + "side) ({}). Everything moved is where it should be; the pipe now finds out which block it was.{}",
                    extractor.pos.toShortString(), side.getName(), e,
                    warnings == MAX_WARNINGS ? " (Not logging further handler errors.)" : "");
        }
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
