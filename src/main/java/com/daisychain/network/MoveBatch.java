package com.daisychain.network;

import net.minecraft.core.BlockPos;
import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import javax.annotation.Nullable;

/**
 * 26.1 port (step P10): the moves of one transfer (one pull side, one resource) share one root transaction, so the
 * blocks' "after commit" work (a chest marking itself changed, a cauldron sending its block update) runs once per
 * transfer instead of once per move. Each move still stands alone: the first one runs in the root itself, every later
 * one in a transaction nested in it, and a move whose two halves don't match is rolled back on its own. NeoForge
 * looks up the caller on every open, so the first move opening the root (rather than root + nested) keeps a
 * one-move transfer at one open, as before.
 * <p>
 * NetworkManager.transfer calls {@link #finish} when the transfer ends, also when it threw: a move left open by the
 * throw is rolled back, every finished one is committed. A commit that throws there can't say which block threw, so
 * that pull side then commits each move by itself for a while ({@link #off}), which names the block (step 185).
 * <p>
 * Only for transfers a pull side starts. A push into a pull side moves inside the pushing block's transaction instead
 * (EnergyTransfer.push), and may run while a batch is open, so it never uses this. One instance, server thread only:
 * transfers never run inside each other there.
 */
final class MoveBatch {
    static final MoveBatch MOVES = new MoveBatch();

    /** This transfer commits each move by itself (a batch commit threw recently). Set by NetworkManager.transfer. */
    boolean off;
    /** The exception a single move's commit threw (off only), for the caller to report. */
    @Nullable
    RuntimeException commitError;
    /**
     * Step P55: the move just kept was rolled back instead, because a handler left a transaction of its own open
     * inside it ({@link #commitError} says so). Nothing of it moved; the caller ends the transfer. Which handler it was
     * isn't known here (the source or the destination): the side then goes move by move, where {@link #leftOpen} names
     * it.
     */
    boolean leaked;

    /** Open from the first move until finish (null when no move has been kept yet and none is open). */
    @Nullable
    private Transaction root;
    /** The move in progress runs in root itself (it is the first one). */
    private boolean inRoot;
    /** The move in progress when it is nested in root, or its own root when off. */
    @Nullable
    private Transaction move;
    /** Step P55: a handler left a transaction open during this transfer (finish reports it). */
    private boolean leakSeen;
    /** Step P55: such a transaction sat on top of root itself, so part of root's moves may be undone: never commit it. */
    private boolean rootPoisoned;
    /**
     * Step P58: the block this side pulls from left a transaction open (a leak found at keep, in a trial, or right after
     * its extract: every destination's insert is checked right after it, so a later leak is the source's).
     * NetworkManager.finishBatch then holds the side off for a long while and clears this.
     */
    boolean sourceLeaked;
    /**
     * Step P56: finish rolled back moves that were already kept (and counted by the caller): the transfer moved nothing.
     * Cleared by NetworkManager.transfer when a transfer starts.
     */
    boolean undoneWhole;
    /**
     * Step P56: a transaction no move of ours opened was found open before a move and closed (finishBatch reports it).
     */
    boolean staleClosed;
    /**
     * Step P56: set by NetworkManager.tick while the pipes' tick runs and no transaction was open when it started, so
     * one found open later is something a block left behind during this tick, safe to close.
     */
    static boolean mayCloseStale;

    private MoveBatch() {
    }

    // ---------------------------------------------------------------- step P61: one root shared across transfers

    /** Most moves one shared root holds before it is committed (fewer when the tick's time limit is small). */
    static final int MAX_GROUP_MOVES = 128;
    /**
     * Step P61: the root that moves between trusted handlers (TrustCache) share across transfers, or null. Opened by the
     * first such move, committed by {@link #flushGroup}: before any other mod's handler is asked anything, when it holds
     * {@link #groupCap} moves, when the time limit runs out, before a network is rebuilt, at the end of the pipes' tick.
     * Nothing but NeoForge's and the game's own code runs inside it, which records every change, so it can be rolled
     * back whole if that code throws ({@link #abortMove}).
     */
    @Nullable
    private Transaction group;
    /** Step P61: moves kept in {@link #group}. */
    int groupMoves;
    /** Step P61: moves a group may hold, set each tick from the time limit (NetworkManager). */
    int groupCap = MAX_GROUP_MOVES;
    /** Step P61: the move in progress runs in {@link #group} itself, with no transaction of its own. */
    private boolean unnested;
    /**
     * Step P61: this transfer has asked only trusted handlers so far, so its moves between trusted pairs may still use
     * the group. Set when a transfer starts ({@link #startTransfer}), cleared for good by {@link #leavePure}.
     */
    boolean pure;
    /** Step P61: game time now (NetworkManager sets it each tick). */
    long now;
    /** Step P61: after a group was rolled back or its commit threw, no group until this game time. */
    long groupOffUntil;
    /**
     * Step P61 (review): the group was rolled back during the current transfer. What that transfer counted (Keep, Fill,
     * Max stock, slot memory) may include moves that are now undone, so it stops; the next transfer counts again.
     */
    boolean groupAborted;
    /** Amount kept in the current transfer so far, so a mid-transfer throw doesn't drop earlier committed moves. */
    int keptMoved;
    /** Step P61: the current source's trust, revoked if a move from it goes wrong in a group. */
    @Nullable
    TrustCache sourceTrust;
    /** Step P61, tests only: the next move in a group into the block at this position throws after its insert. */
    @Nullable
    static BlockPos failInto;
    /** Step P61, tests only: grouped inserts into failInto let through before the one that throws. */
    static int failSkip;
    /** Step P61: counters for the tests (roots opened for groups, groups committed, groups rolled back). */
    static int groupsOpened;
    static int groupsCommitted;
    static int groupsRolledBack;

    /**
     * Step P61: a transfer starts. It may use the group if allowed (no lag probe running, grouping not switched off after
     * a failure, its side not committing move by move); otherwise the group is committed now, so nothing of it is open
     * while other handlers run. Fluids, energy and chemicals (handlersLater) commit it only once they have a handler to
     * ask ({@link #flushGroup}): a turn that finds nothing to pull from (a universal pipe between chests asks for fluid
     * and energy every run) leaves the group open for the next item transfer.
     */
    void startTransfer(boolean mayGroup, boolean handlersLater) {
        // A pause longer than a pause can be is from another world (the game time went back): over.
        pure = mayGroup && !off && (now >= groupOffUntil || groupOffUntil - now > HandlerFailures.QUARANTINE_TICKS);
        sourceTrust = null;
        groupAborted = false;
        keptMoved = 0;
        if (!pure && !handlersLater) {
            flush();
        }
    }

    /**
     * Step P61: this transfer is about to ask a handler that isn't trusted (or a trusted one in a way a group can't hold):
     * the group is committed first, and the rest of the transfer moves in its own root, as before.
     */
    void leavePure() {
        pure = false;
        flush(); // even when not pure: a transfer that started outside the group may still find it open (fluids, energy)
    }

    /**
     * Step P59: starts one move. Step P61: a move between two trusted handlers (trustedPair, checked by the caller) in a
     * transfer still {@link #pure} runs in the shared group root itself: no transaction is opened for it. Any other move
     * leaves the group first ({@link #leavePure}) and runs as before.
     */
    TransactionContext begin(boolean trustedPair) {
        if (trustedPair && pure && root == null && move == null && !sourceLeaked) {
            if (group == null) {
                group = openRoot();
                groupsOpened++;
            }
            unnested = true;
            leaked = false;
            return group;
        }
        leavePure();
        return begin();
    }

    /**
     * Step P59: commits the moves of trusted pairs that several transfers share (step P61). Called at every point where
     * the pipes' tick must not leave them open: the time limit running out, a network being rebuilt, the end of the
     * pipes' tick. Never throws.
     */
    static void flushGroup() {
        MOVES.flush();
    }

    private void flush() {
        Transaction g = group;
        if (g == null) {
            return;
        }
        if (unnested) {
            abortGroup(); // a move was still in progress (only after a throw in our own code): roll the group back
            return;
        }
        group = null;
        groupMoves = 0;
        try {
            g.commit();
            groupsCommitted++;
        } catch (RuntimeException e) {
            groupOffUntil = now + HandlerFailures.QUARANTINE_TICKS;
            pure = false; // the pause starts now: the rest of this transfer opens no new group
            if (e instanceof IllegalStateException && TransactionLeaks.closeLeaks(g.depth())) {
                // Something left a transaction open on top of the group (only a capability lookup can run other code in
                // there): what it did was rolled back with it, and the group is rolled back too.
                try {
                    TransactionLeaks.closeQuietly(g);
                } catch (RuntimeException ignored) {
                    // closed anyway
                }
                groupsRolledBack++;
                groupAborted = true;
                keptMoved = 0;
                HandlerFailures.groupFailed(e, false);
            } else {
                // A container's commit callback threw: NeoForge applied every change first, so everything moved.
                groupsCommitted++;
                HandlerFailures.groupFailed(e, true);
            }
        }
    }

    /**
     * Step P61: rolls the whole group back (every move in it, from every transfer since it opened) and switches groups
     * off for a while. Only after NeoForge's or the game's own code threw, or did what it can't do, inside it.
     */
    private void abortGroup() {
        Transaction g = group;
        group = null;
        groupMoves = 0;
        unnested = false;
        pure = false;
        groupAborted = true;
        keptMoved = 0;
        groupOffUntil = now + HandlerFailures.QUARANTINE_TICKS;
        if (g != null) {
            groupsRolledBack++;
            try {
                TransactionLeaks.closeQuietly(g);
            } catch (RuntimeException ignored) {
                // closed anyway
            }
        }
    }

    /** Step P61: whether the shared group root is open right now. */
    boolean groupOpen() {
        return group != null;
    }

    /**
     * Step P61: after a transfer, whether a transaction is still open that isn't the group (anything at all when there
     * is no group, else anything on top of it). One thread-local read.
     */
    boolean somethingLeftOpen() {
        Transaction g = group;
        if (g == null) {
            return Transaction.getLifecycle() != Transaction.Lifecycle.NONE;
        }
        try {
            return Transaction.getCurrentOpenedTransaction() != g;
        } catch (IllegalStateException closing) {
            return true;
        }
    }

    /** Step P61: closes what {@link #somethingLeftOpen} found; a group with something on top of it is rolled back. */
    void closeLeftOpen() {
        if (group != null) {
            TransactionLeaks.closeLeaks(group.depth());
            abortGroup();
            HandlerFailures.groupFailed(new IllegalStateException("a transaction was left open on top of the group"),
                    false);
        } else {
            TransactionLeaks.closeLeaks(-1);
        }
    }

    /** Starts one move; everything the move changes goes into the returned transaction. */
    TransactionContext begin() {
        if (sourceLeaked) {
            throw STOP; // step P58: nothing more is asked of a source that left a transaction open
        }
        leaked = false;
        if (off) {
            move = openRoot();
            return move;
        }
        if (root == null) {
            root = openRoot();
            inRoot = true;
            return root;
        }
        try {
            move = Transaction.open(root);
        } catch (IllegalStateException e) {
            // Step P55: root isn't the current transaction: an earlier move's handler left one open on top of it.
            if (TransactionLeaks.closeLeaks(root.depth())) {
                leakSeen = true;
                rootPoisoned = true;
            }
            throw e;
        }
        return move;
    }

    /**
     * Keeps the move in progress. Inside a batch it becomes final when the transfer ends; off, it is committed now.
     * Returns true if that commit threw (off only; the change is applied anyway, see {@link #commitError}). Step P55: if
     * the commit couldn't run because a handler left its own transaction open, the move is rolled back instead and
     * {@link #leaked} is set (returns false).
     */
    boolean keep() {
        if (unnested) {
            unnested = false; // step P61: final when the group is committed
            groupMoves++;
            return false;
        }
        if (inRoot) {
            inRoot = false;
            // Step P56: once per transfer: the source may have left a transaction open on top of root in this first move
            // (the destination's are caught right after its insert). Then this move, the only one so far, is rolled
            // back now, so the caller doesn't count it.
            if (TransactionLeaks.closeLeaks(root.depth())) {
                Transaction t = root;
                root = null;
                TransactionLeaks.closeQuietly(t);
                leaked = true;
                leakSeen = true;
                sourceLeaked = true; // step P58
            }
            return false;
        }
        Transaction t = move;
        move = null;
        try {
            t.commit();
            return false;
        } catch (RuntimeException e) {
            commitError = e;
            // Step P57: only a bare IllegalStateException means the commit never ran (NeoForge checks "is it the current
            // transaction" before changing anything); a commit callback's failure comes wrapped, after the change.
            if (e instanceof IllegalStateException && TransactionLeaks.closeLeaks(t.depth())) { // t is still open
                TransactionLeaks.closeQuietly(t); // only this move is rolled back; the rest of the batch is fine
                leaked = true;
                leakSeen = true;
                sourceLeaked = true; // step P58: the destination's insert was checked already
                return false;
            }
            // Only a root can throw here: NeoForge applies every change of a committed root before its callbacks run.
            return true;
        }
    }

    /**
     * Step P59: rolls back the move in progress after it may have changed something (a handler threw or left a
     * transaction open, or the two halves didn't match). {@link #drop} is for a move that changed nothing (the destination
     * took none). The same for now; step P61 tells them apart for moves that share a root across transfers.
     */
    void abortMove() {
        if (unnested) {
            // Step P61: it has no transaction of its own, so the whole group goes back (every move in it).
            if (sourceTrust != null) {
                sourceTrust.revoke();
            }
            abortGroup();
            HandlerFailures.groupFailed(new IllegalStateException("a move between plain containers went wrong"), false);
            return;
        }
        drop();
    }

    /** Rolls back the move in progress (and only it). */
    void drop() {
        if (unnested) {
            unnested = false; // step P61: the destination took none, so nothing changed
            return;
        }
        if (inRoot) {
            inRoot = false;
            Transaction t = root;
            root = null;
            leakSeen |= TransactionLeaks.closeQuietly(t);
            return;
        }
        Transaction t = move;
        move = null;
        if (t != null) {
            leakSeen |= TransactionLeaks.closeQuietly(t);
        }
    }

    /**
     * A rolled-back look ("how much would this give?") between moves: nested in the batch if one is open, else a root
     * of its own. Close it right away (try-with-resources).
     */
    Transaction trial() {
        leavePure(); // step P61: a trial is a root of its own (or nested in this transfer's), never in the group
        if (sourceLeaked) {
            throw STOP; // step P58
        }
        if (root == null) {
            return openRoot();
        }
        try {
            return Transaction.open(root);
        } catch (IllegalStateException e) {
            if (TransactionLeaks.closeLeaks(root.depth())) { // step P55, as in begin
                leakSeen = true;
                rootPoisoned = true;
            }
            throw e;
        }
    }

    /**
     * Step P56: right after the destination's insert, before the source is asked: closes what the destination left open
     * on top of the move and returns true if there was any (the caller then drops the move and leaves the destination
     * alone). It has to be now: a source that shares the destination's storage (two sides of one block or one storage
     * network) would otherwise write its undo record under the leaked transaction, and rolling both back would leave
     * the moved amount twice. One thread-local read per move.
     */
    boolean destinationLeftOpen() {
        Transaction t = inRoot ? root : move;
        if (t == null || !TransactionLeaks.closeLeaks(t.depth())) {
            return false;
        }
        if (!inRoot && !off) {
            TransactionLeaks.countNestedDestinationLeak(); // for the tests
        }
        return true;
    }

    /**
     * Step P55, move by move only (off, after a leak): closes what the source just left open on top of the move and
     * returns true if there was any. Batched, this costs nothing: the leak is found when the move or the batch is kept,
     * and the side goes move by move.
     */
    boolean sourceLeftOpen() {
        if (off && move != null && TransactionLeaks.closeLeaks(move.depth())) {
            sourceLeaked = true; // step P58
            return true;
        }
        return false;
    }

    /**
     * Step P56: openRoot, but if a transaction none of ours opened is still open on this thread during the pipes' tick
     * (a block's handler, or its commit callback, opened it and never closed it), it is closed first. Costs nothing
     * unless openRoot throws.
     */
    private Transaction openRoot() {
        try {
            return Transaction.openRoot();
        } catch (IllegalStateException e) {
            if (!mayCloseStale || group != null || root != null || move != null || !TransactionLeaks.closeLeaks(-1)) {
                throw e;
            }
            staleClosed = true;
            TransactionLeaks.countBeforeMove();
            return Transaction.openRoot();
        }
    }

    /** Step P55: closes a {@link #trial()} (a leak inside it is closed too and reported by finish). */
    void closeTrial(Transaction t) {
        if (TransactionLeaks.closeQuietly(t)) {
            leakSeen = true;
            sourceLeaked = true; // step P58: only the source is asked in a trial
        }
    }

    /** Step P55: a leak was found in this transfer (finish reports it). */
    boolean leakPending() {
        return leakSeen || rootPoisoned || sourceLeaked;
    }

    /**
     * Ends the transfer: rolls back a move left open by a throw, commits every kept move. Returns the exception the
     * commit threw, or null. The moves are applied either way (NeoForge applies before running callbacks). Step P55:
     * if a handler left a transaction open on top of the batch, the whole batch is rolled back instead (nothing of it
     * moved, {@link #undoneWhole}) and a {@link Leaked} is returned. Step P56: never throws (a rollback callback that
     * throws is returned instead), and every field is cleared first, so nothing stale is left for the next transfer.
     */
    @Nullable
    RuntimeException finish() {
        sourceTrust = null; // the singleton must not keep the last source container alive between transfers
        if (unnested) {
            abortGroup(); // step P61: a move in the group was left in progress (a throw in our own code)
        }
        Transaction m = move;
        move = null;
        Transaction t = root;
        root = null;
        boolean wasInRoot = inRoot;
        inRoot = false;
        boolean poisoned = rootPoisoned;
        rootPoisoned = false;
        boolean leak = leakSeen;
        leakSeen = false;
        RuntimeException result = null;
        if (m != null) {
            try {
                leak |= TransactionLeaks.closeQuietly(m);
            } catch (RuntimeException e) {
                result = e;
            }
        }
        if (t != null) {
            if (wasInRoot || poisoned || result != null) {
                // the first move was still in progress, or the batch can't be trusted: rolled back
                if (!wasInRoot) {
                    undoneWhole = true;
                }
                try {
                    leak |= TransactionLeaks.closeQuietly(t);
                } catch (RuntimeException e) {
                    if (result == null) {
                        result = e;
                    }
                }
            } else {
                try {
                    t.commit();
                } catch (RuntimeException e) {
                    // Step P57: as in keep, only a bare IllegalStateException means the commit never ran.
                    if (e instanceof IllegalStateException && TransactionLeaks.closeLeaks(0)) { // t is still open
                        leak = true;
                        undoneWhole = true;
                        try {
                            TransactionLeaks.closeQuietly(t);
                        } catch (RuntimeException e2) {
                            result = e2;
                        }
                    } else {
                        result = e;
                    }
                }
            }
        }
        if (leak) {
            return new Leaked();
        }
        return result;
    }

    /** Step P58: ends a transfer whose source left a transaction open (caught by NetworkManager.transfer). */
    private static final RuntimeException STOP = new SourceLeakedStop();

    private static final class SourceLeakedStop extends RuntimeException {
        SourceLeakedStop() {
            super("the source left a transaction open", null, false, false);
        }
    }

    /** Step P55: what finish returns when a handler left a transaction open during the transfer. */
    static final class Leaked extends IllegalStateException {
        Leaked() {
            super("A block's handler left a transaction open; what it touched was rolled back");
        }
    }
}
