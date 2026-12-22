package com.daisychain.network;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;

/**
 * Step 185 (zerobit): another mod's inventory, tank or battery that throws while a pipe works with it. Such a block is
 * left alone for a while (QUARANTINE_TICKS) instead of crashing the server tick. On 26.1 the move it threw in is
 * rolled back (or, if its commit threw, already applied and counted). The first few are logged with the position, then logging stops. Chemicals have
 * their own version of this (Chemicals.handlerFailed, step 184). Server thread only.
 */
public final class HandlerFailures {
    /** How long a destination whose handler threw is skipped (10 s). */
    public static final int QUARANTINE_TICKS = 200;
    /**
     * Step P58: how long a block that left a transaction of its own open is skipped (1 hour of game time). Such a block
     * can make a rollback restore the wrong state (if it also wrote to our transaction after leaking, nothing anyone
     * does can undo it cleanly), so it is kept away far longer than one that only threw.
     */
    static final int LEAK_HOLD_TICKS = 72_000;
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

    /**
     * Step P61: something went wrong in the root that moves between trusted handlers share across transfers.
     * applied: its commit callback threw after everything was applied; otherwise the whole group was rolled back (nothing
     * of it moved). Either way the pipes move transfer by transfer, as before, for QUARANTINE_TICKS.
     */
    static void groupFailed(RuntimeException e, boolean applied) {
        warn(applied ? "finishing moves between plain containers (everything moved is where it should be)"
                : "moving between plain containers (those moves were undone)", e);
    }

    /** Step P58: a destination left a transaction of its own open: skipped for LEAK_HOLD_TICKS. */
    static void destinationLeaked(ServerLevel level, PipeNetwork.Endpoint destination, String resource) {
        destination.hold(level, level.getGameTime() + LEAK_HOLD_TICKS);
        leakWarn("moving " + resource + " into the block at " + destination.targetPos().toShortString());
    }

    /** Step P58: the block a pull side takes from left a transaction of its own open: the side stops for LEAK_HOLD_TICKS. */
    static void sourceLeaked(ServerLevel level, Extractor extractor, Direction side) {
        extractor.sideHeldUntil[side.get3DDataValue()] = level.getGameTime() + LEAK_HOLD_TICKS;
        extractor.heldSource[side.get3DDataValue()] = PipeNetwork.blockIdentity(level, extractor.pos.relative(side));
        leakWarn("pulling from the block next to " + extractor.pos.toShortString() + " (" + side.getName() + " side)");
    }

    private static void leakWarn(String what) {
        warnings++;
        if (warnings <= MAX_WARNINGS) {
            Daisychain.LOGGER.warn("Daisychain: a block's handler left a transaction of its own open while {}. What it "
                    + "touched was rolled back and the block is left alone for an hour of game time: a block that does "
                    + "this can duplicate or lose things in any mod's transfers.{}", what,
                    warnings == MAX_WARNINGS ? " (Not logging further handler errors.)" : "");
        }
    }

    /** Step P55: what a destination that says it took more than it was offered is reported with. */
    static IllegalStateException tookMore(int took, int offered) {
        return new IllegalStateException("said it took " + took + " when offered " + offered);
    }

    /** Step P55: thrown when a source left a transaction of its own open (move by move); the transfer's catch logs it. */
    static IllegalStateException sourceLeftOpen() {
        return new IllegalStateException("the source left a transaction of its own open");
    }

    /**
     * Step P55: a handler left a transaction of its own open during a transfer from this side (MoveBatch.Leaked),. What it touched was rolled back; the side now commits move
     * by move for a while, which names the block.
     */
    static void leak(Extractor extractor, Direction side, RuntimeException e) {
        warn("moving from the pipe at " + extractor.pos.toShortString() + " (" + side.getName()
                + " side): a block's handler left a transaction open, so what it did was undone", e);
    }

    /**
     * Step P56: a transaction was still open after this side's transfer (a block's commit callback, or a handler called
     * outside a move, opened it and never closed it), or one was found open before a move. It was closed.
     */
    static void leftOverAfterTransfer(Extractor extractor, Direction side) {
        warn("moving from the pipe at " + extractor.pos.toShortString() + " (" + side.getName()
                + " side): a transaction a block opened was still open, so it was closed",
                new IllegalStateException("transaction left open"));
    }

    /** Step P55: a transaction was still open after the pipes' tick (a leak no transfer caught); it was closed. */
    static void leftOverAfterTick() {
        warn("moving things through pipes: a transaction was still open afterwards, so it was closed",
                new IllegalStateException("transaction left open"));
    }

    /** A block next to a pipe threw when the pipe asked whether it takes items, fluids or energy (its arm). */
    public static void asking(BlockPos block, RuntimeException e) {
        warn("asking the block at " + block.toShortString() + " what it offers", e);
    }

    private static void warn(String what, RuntimeException e) {
        warnings++;
        if (warnings == 1) {
            // The first one with its stack trace (it may also be a Daisychain bug, which this catch would hide).
            Daisychain.LOGGER.warn("Daisychain: a block's handler threw while {}. The server will keep ticking.", what, e);
        } else if (warnings <= MAX_WARNINGS) {
            Daisychain.LOGGER.warn("Daisychain: a block's handler threw while {} ({}). The server will keep ticking.{}", what, e,
                    warnings == MAX_WARNINGS ? " (Not logging further handler errors.)" : "");
        }
    }
}
