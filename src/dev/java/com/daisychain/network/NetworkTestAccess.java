package com.daisychain.network;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;

import javax.annotation.Nullable;

/**
 * Dev only: what the game tests need from inside the network package. It is in the same package, so the mod itself
 * needs no public methods that only tests call.
 */
public final class NetworkTestAccess {
    private NetworkTestAccess() {
    }

    /** True while caches for that face of that block are held (in use or waiting to be dropped). */
    public static boolean holdsTargetCaps(NetworkManager manager, BlockPos target, Direction face) {
        return manager.targetCaps[face.get3DDataValue()].containsKey(target.asLong());
    }

    /** True if the pipe at pos has registered pull sides. */
    public static boolean hasExtractor(NetworkManager manager, BlockPos pos) {
        return manager.extractorsByPos.containsKey(pos.asLong());
    }

    /** Step P58: how many transfers of the pipe at pos were rolled back whole for a leak (-1: not a pull pipe). */
    public static int undoneBatches(NetworkManager manager, BlockPos pos) {
        Extractor extractor = manager.extractorsByPos.get(pos.asLong());
        return extractor == null ? -1 : extractor.undoneBatches;
    }

    // ---------------------------------------------------------------- shared roots (step P61)

    /**
     * The pipe at pos never shares a root across transfers (so a test can run the same layout both ways side by side).
     */
    public static void setGroupingOff(NetworkManager manager, BlockPos pos, boolean off) {
        Extractor extractor = manager.extractorsByPos.get(pos.asLong());
        if (extractor == null) {
            throw new IllegalStateException("No pulling pipe at " + pos);
        }
        extractor.groupingOff = off;
    }

    /**
     * The next move in a shared root into the block at pos (absolute) throws right after the block took the items, as
     * if the game's own code had thrown there.
     */
    public static void failNextGroupedMoveInto(@Nullable BlockPos pos) {
        failGroupedMoveInto(pos, 0);
    }

    /** Like failNextGroupedMoveInto, after letting skip grouped moves into pos through. */
    public static void failGroupedMoveInto(@Nullable BlockPos pos, int skip) {
        MoveBatch.failInto = pos;
        MoveBatch.failSkip = skip;
    }

    /** Whether the failure set by failNextGroupedMoveInto hasn't happened yet. */
    public static boolean groupedFailPending() {
        return MoveBatch.failInto != null;
    }

    /** Ends the pause on shared roots that a failed group starts, so later tests can group. */
    public static void endGroupPause() {
        MoveBatch.MOVES.groupOffUntil = 0L;
    }

    /** Whether the pipes' shared root is open right now. */
    public static boolean groupOpen() {
        return MoveBatch.MOVES.groupOpen();
    }

    /** Shared group roots opened, committed and rolled back since the server started. */
    public static int groupsOpened() {
        return MoveBatch.groupsOpened;
    }

    public static int groupsCommitted() {
        return MoveBatch.groupsCommitted;
    }

    public static int groupsRolledBack() {
        return MoveBatch.groupsRolledBack;
    }

    // ---------------------------------------------------------------- leaked transactions (TransactionLeaks)

    public static int closedBeforeMove() {
        return TransactionLeaks.beforeMove;
    }

    public static int nestedDestinationLeaks() {
        return TransactionLeaks.nestedDestinationLeaks;
    }

    public static int closedAfterTransfer() {
        return TransactionLeaks.afterTransfer;
    }

    public static int closedAfterTick() {
        return TransactionLeaks.afterTick;
    }

    /**
     * Takes away every pulling pipe earlier tests left behind. They keep moving things, and the shared root and its
     * counters belong to the whole server. For the first line of a test that has a batch to itself.
     */
    public static void removeOldPipes(ServerLevel level) {
        for (long pos : NetworkManager.get(level).extractorsByPos.keySet().toLongArray()) {
            level.removeBlock(BlockPos.of(pos), false);
        }
    }
}
