package com.daisychain.network;

import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

/**
 * Step P55: another mod's handler that opens a transaction of its own and never closes it. NeoForge keeps that
 * transaction open on the thread, so our own commit and close throw, and every later transaction on the server thread
 * fails (for every mod). These close what was left open, so the server keeps running.
 */
public final class TransactionLeaks {
    /** Step P56: transactions found still open after a transfer, closed by NetworkManager.finishBatch (for the tests). */
    private static int afterTransfer;
    /** Step P56: transactions the tick's backstop had to close: none should ever get that far (for the tests). */
    private static int afterTick;

    /** Step P57: transactions found open before a move and closed (MoveBatch.openRoot), for the tests. */
    private static int beforeMove;
    /** Step P57: batches rolled back whole for a leak after moves were kept, for the tests. */
    private static int undoneBatches;

    private TransactionLeaks() {
    }

    public static int closedBeforeMove() {
        return beforeMove;
    }

    public static int undoneBatches() {
        return undoneBatches;
    }

    /** Step P58: destination leaks caught in a move nested in a batch, for the tests. */
    private static int nestedDestinationLeaks;

    public static int nestedDestinationLeaks() {
        return nestedDestinationLeaks;
    }

    static void countNestedDestinationLeak() {
        nestedDestinationLeaks++;
    }

    static void countBeforeMove() {
        beforeMove++;
    }

    static void countUndoneBatch() {
        undoneBatches++;
    }

    /** Step P61, for the tests: shared group roots opened, committed and rolled back since the server started. */
    public static int groupsOpened() {
        return MoveBatch.groupsOpened;
    }

    public static int groupsCommitted() {
        return MoveBatch.groupsCommitted;
    }

    public static int groupsRolledBack() {
        return MoveBatch.groupsRolledBack;
    }

    public static int closedAfterTransfer() {
        return afterTransfer;
    }

    public static int closedAfterTick() {
        return afterTick;
    }

    static void countAfterTransfer() {
        afterTransfer++;
    }

    static void countAfterTick() {
        afterTick++;
    }

    /**
     * Step P55: rolls back every transaction above depth on this thread: ones a handler opened and left open. Returns
     * true if there were any. A handler's own rollback that throws is ignored here (its transaction is closed anyway).
     */
    @SuppressWarnings("deprecation") // the only way to reach a transaction someone else left open
    public static boolean closeLeaks(int depth) {
        boolean any = false;
        for (int guard = 0; guard < 64; guard++) {
            TransactionContext current;
            try {
                current = Transaction.getCurrentOpenedTransaction();
            } catch (IllegalStateException closing) {
                return any; // the top one is closing right now: not ours to touch
            }
            if (current == null || current.depth() <= depth) {
                return any;
            }
            any = true;
            try {
                ((Transaction) current).close();
            } catch (RuntimeException ignored) {
                // A handler's rollback threw; NeoForge has still closed the transaction.
            }
        }
        return any;
    }

    /**
     * Step P55: rolls t back; if a handler left a transaction open on top of it, those are rolled back first. Returns
     * true if there were any. A throwing rollback callback is passed on, as close() would.
     */
    public static boolean closeQuietly(Transaction t) {
        try {
            t.close();
            return false;
        } catch (IllegalStateException e) {
            if (!closeLeaks(t.depth())) {
                throw e;
            }
            t.close();
            return true;
        }
    }
}
