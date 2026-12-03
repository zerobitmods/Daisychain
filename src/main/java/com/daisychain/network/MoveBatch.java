package com.daisychain.network;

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

    /** Open from the first move until finish (null when no move has been kept yet and none is open). */
    @Nullable
    private Transaction root;
    /** The move in progress runs in root itself (it is the first one). */
    private boolean inRoot;
    /** The move in progress when it is nested in root, or its own root when off. */
    @Nullable
    private Transaction move;

    private MoveBatch() {
    }

    /** Starts one move; everything the move changes goes into the returned transaction. */
    TransactionContext begin() {
        if (off) {
            move = Transaction.openRoot();
            return move;
        }
        if (root == null) {
            root = Transaction.openRoot();
            inRoot = true;
            return root;
        }
        move = Transaction.open(root);
        return move;
    }

    /**
     * Keeps the move in progress. Inside a batch it becomes final when the transfer ends; off, it is committed now.
     * Returns true if that commit threw (off only; the change is applied anyway, see {@link #commitError}).
     */
    boolean keep() {
        if (inRoot) {
            inRoot = false;
            return false;
        }
        Transaction t = move;
        move = null;
        try {
            t.commit();
            return false;
        } catch (RuntimeException e) {
            // Only a root can throw here: NeoForge applies every change of a committed root before its callbacks run.
            commitError = e;
            return true;
        }
    }

    /** Rolls back the move in progress (and only it). */
    void drop() {
        if (inRoot) {
            inRoot = false;
            Transaction t = root;
            root = null;
            t.close();
            return;
        }
        Transaction t = move;
        move = null;
        t.close();
    }

    /**
     * A rolled-back look ("how much would this give?") between moves: nested in the batch if one is open, else a root
     * of its own. Close it right away (try-with-resources).
     */
    Transaction trial() {
        return root != null ? Transaction.open(root) : Transaction.openRoot();
    }

    /**
     * Ends the transfer: rolls back a move left open by a throw, commits every kept move. Returns the exception the
     * commit threw, or null. The moves are applied either way (NeoForge applies before running callbacks).
     */
    @Nullable
    RuntimeException finish() {
        if (move != null) {
            Transaction t = move;
            move = null;
            t.close();
        }
        Transaction t = root;
        root = null;
        if (t == null) {
            return null;
        }
        if (inRoot) {
            inRoot = false;
            t.close(); // the first move was still in progress: rolled back
            return null;
        }
        try {
            t.commit();
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }
}
