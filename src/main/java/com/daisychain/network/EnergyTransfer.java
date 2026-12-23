package com.daisychain.network;

import com.daisychain.block.PipeKind;
import com.daisychain.config.UpgradeSpeeds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.SnapshotJournal;
import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import javax.annotation.Nullable;

import java.util.Arrays;
import java.util.List;

/**
 * Moves energy (FE) from one pulling side to the network's destinations (step 30). The pipe never stores energy.
 * 26.1 port (step P9): on NeoForge 26.1's EnergyHandler directly. Every move is one transaction: insert into the
 * destination, take exactly that much out of the source, commit only if both match; anything else is rolled back, so
 * nothing needs putting back (1.21.1: simulate, real extract, real receive, put back what wasn't taken). A push
 * (energy another block pushes into a pull side) moves inside the pushing block's transaction. Energy is never
 * created here.
 * Step 122: energy has one mode, an even split like Mekanism cables (Send to is ignored for energy): highest priority
 * first, and within a priority every destination gets an equal share; what one can't take is split again among the rest.
 * Amounts, in FE: Batch (max per transfer, capped by the upgrade), Keep in source (leave this much in the source),
 * Fill destination to (stop once a destination holds this much), the destination's Max stock. An energy storage is one
 * number, so counting is a single call and never paused. No allocation.
 */
final class EnergyTransfer {
    /** Which resource this class moves (per-resource settings and status bits, step 31). */
    private static final int RESOURCE = PipeKind.ENERGY_RES;
    /** roomFor result: neither the pull side's Fill nor the destination's Max stock limits it. */
    private static final long NO_LIMIT = Long.MAX_VALUE;

    private EnergyTransfer() {
    }

    /**
     * Returns the FE moved. extractor.calls holds the handler calls this transfer made.
     * tierAmount = most FE this transfer may move (the upgrade's amount); sideBatch = the side's Batch (0 = Max);
     * keep / fill = the side's Keep in source / Fill destination to (0 = off).
     */
    static int transfer(ServerLevel level, Extractor extractor, Direction side, List<PipeNetwork.Endpoint> destinations,
                        boolean allowSelfFeed, int tierAmount, int sideBatch, int keep, int fill, int maxCalls) {
        extractor.calls = 0;
        int sideIndex = side.get3DDataValue();
        // An energy storage can always be counted (one call), so these notices never apply to energy pipes.
        extractor.keepPausedMask &= ~Extractor.statusBit(RESOURCE, sideIndex);
        extractor.fillPausedMask &= ~Extractor.statusBit(RESOURCE, sideIndex);
        if (destinations.isEmpty() || tierAmount <= 0) {
            return 0;
        }
        EnergyHandler source = extractor.energySource(level, side);
        if (source == null) {
            return 0;
        }
        MoveBatch.flushGroup(); // step P61: the shared root is committed before another mod's handler is asked anything
        setUpRoutes(level, extractor);
        int limit = sideBatch > 0 ? Math.min(sideBatch, tierAmount) : tierAmount;
        if (keep > 0) {
            int stored = source.getAmountAsInt();
            extractor.calls++;
            long spare = (long) stored - keep;
            if (spare <= 0) {
                extractor.sawItems = stored > 0; // has energy, all of it kept: back off like a blocked side
                return 0;
            }
            limit = (int) Math.min(limit, spare);
        }
        BlockPos sourcePos = extractor.pos.relative(side);
        PipeNetwork.Endpoint only = onlyDestination(destinations, sourcePos, allowSelfFeed);
        if (only != null) {
            // Step P52: one destination (most energy lines). The source is only ever asked once per transfer there, so
            // the rolled-back take below isn't needed to stay within one call's worth: one move (one transaction
            // instead of two). Step P54: asked for the full amount, not what the source says it holds (some give more
            // than they report); a short take is rolled back and asked once more for what it gave (tryMove), so it
            // moves what the rolled-back take would have offered.
            int moved = moveToOnly(level, extractor, sideIndex, source, limit, only, fill);
            if (moved > 0) {
                extractor.sawItems = true;
                return moved;
            }
            // Nothing moved: the look tells "the destination is full" from "nothing comes out" (sawItems).
            Transaction trial = MoveBatch.MOVES.trial();
            try {
                extractor.sawItems = source.extract(limit, trial) > 0;
            } finally {
                MoveBatch.MOVES.closeTrial(trial); // step P55: also closes what the source left open
            }
            if (MoveBatch.MOVES.sourceLeaked) {
                extractor.sawItems = false; // step P58: it left one open: nothing more is asked of it
            }
            extractor.calls++;
            return 0;
        }
        int offer;
        // 26.1: 1.21.1's simulated extract, a take that is rolled back. Kept for energy (step P10 dropped it for items
        // and fluids): many generators give less per call than they hold, which a look can't tell.
        Transaction trial = MoveBatch.MOVES.trial();
        try {
            offer = Math.min(limit, source.extract(limit, trial)); // step 195: never past the limit
        } finally {
            MoveBatch.MOVES.closeTrial(trial); // step P55: also closes what the source left open
        }
        if (MoveBatch.MOVES.sourceLeaked) {
            return 0; // step P58: it left one open: nothing more is asked of it
        }
        extractor.calls++;
        if (offer <= 0) {
            return 0; // empty, or the block doesn't let energy out
        }
        extractor.sawItems = true; // the source has something to give
        return splitEvenly(level, extractor, sideIndex, source, offer, destinations, sourcePos, allowSelfFeed, fill,
                maxCalls, null);
    }

    /**
     * Step P52: the one destination splitEvenly would send to (same test: not the source itself unless self-feed is
     * on, and its insert side not switched off), or null if there are none or more than one.
     */
    @Nullable
    private static PipeNetwork.Endpoint onlyDestination(List<PipeNetwork.Endpoint> destinations, BlockPos sourcePos,
                                                        boolean allowSelfFeed) {
        PipeNetwork.Endpoint only = null;
        for (int i = 0, n = destinations.size(); i < n; i++) {
            PipeNetwork.Endpoint candidate = destinations.get(i);
            if ((allowSelfFeed || !candidate.targetPos().equals(sourcePos)) && candidate.acceptsEnergy()) {
                if (only != null) {
                    return null;
                }
                only = candidate;
            }
        }
        return only;
    }

    /**
     * Step P52: splitEvenly's work for a single destination, done once: its share is the whole offer, capped by the
     * route speed and its room (Fill destination to / Max stock). One move; no second pass, so the source is asked at
     * most once for energy that stays (a short take is retried once inside tryMove, rolled back first). Returns FE moved.
     */
    private static int moveToOnly(ServerLevel level, Extractor extractor, int sideIndex, EnergyHandler source, int offer,
                                  PipeNetwork.Endpoint destination, int fill) {
        int share = Math.min(offer, extractor.routeCap(sideIndex, destination)); // step 84: route speed
        if (share <= 0) {
            return 0;
        }
        EnergyHandler target = destination.energyHandler(level);
        if (target == null || target == source) {
            return 0;
        }
        long room = roomFor(level, extractor, destination, target, fill);
        if (room != NO_LIMIT) {
            if (room <= 0) {
                return 0;
            }
            share = (int) Math.min(share, room);
        }
        int result = tryMove(level, extractor, sideIndex, source, share, target, destination, null);
        if (result <= 0) {
            return 0;
        }
        return result;
    }

    /**
     * Route caps for every (side's best tier, route tier) pair. A row is worked out from the config the first time a
     * game tick needs it, so a config change applies from the next tick. Server thread only.
     */
    private static final int[][] ROUTE_CAPS = new int[6][6];
    private static final long[] ROUTE_CAPS_TICK = new long[6];

    static {
        forgetRouteCaps();
    }

    /** When the server stops: the next world can have the same game time and another config. */
    static void forgetRouteCaps() {
        Arrays.fill(ROUTE_CAPS_TICK, Long.MIN_VALUE);
    }

    /** Step 84: each destination gets at most what the route to it carries in this transfer (energy pipes only). */
    private static void setUpRoutes(ServerLevel level, Extractor extractor) {
        if (extractor.kind != PipeKind.ENERGY) {
            return;
        }
        int best = extractor.bestRouteTier >= 0 && extractor.bestRouteTier < ROUTE_CAPS.length
                ? extractor.bestRouteTier : 0;
        int[] row = ROUTE_CAPS[best];
        long now = level.getGameTime();
        if (now != ROUTE_CAPS_TICK[best]) {
            ROUTE_CAPS_TICK[best] = now;
            // Routes slower to refill than this side's interval carry proportionally less (all equal with the default
            // config).
            int sideInterval = UpgradeSpeeds.energyInterval(best);
            for (int t = 0; t < row.length; t++) {
                long cap = (long) UpgradeSpeeds.energyFe(t) * sideInterval
                        / Math.max(1, UpgradeSpeeds.energyInterval(t));
                row[t] = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, cap));
            }
        }
        extractor.tierCap = row;
    }

    /**
     * Step 109: energy a block pushes into this pull side (a Flux Point, a cable, a generator that pushes). The pipe
     * still stores nothing: the FE goes straight on to the destinations by the side's usual rules (priority, even split,
     * Fill destination to, Max stock, route speed) and whatever they don't take is refused, so it stays in the block
     * that pushed it. amount is already capped by the side's speed. Returns the FE taken. No allocation.
     * 26.1 (step P9): every move is a transaction nested in transaction (the pushing block's, or one opened for it), so
     * it counts only if that one commits. A block that wants to know how much would be taken rolls its own back
     * (1.21.1's simulate flag is gone).
     */
    static int push(ServerLevel level, Extractor extractor, Direction side, List<PipeNetwork.Endpoint> destinations,
                    boolean allowSelfFeed, int amount, int fill, int maxCalls, TransactionContext transaction) {
        extractor.calls = 0;
        if (destinations.isEmpty() || amount <= 0) {
            return 0;
        }
        setUpRoutes(level, extractor);
        BlockPos sourcePos = extractor.pos.relative(side);
        PushSource source = extractor.pushSource;
        source.offer(amount);
        int taken;
        try {
            splitEvenly(level, extractor, side.get3DDataValue(), source, amount, destinations, sourcePos,
                    allowSelfFeed, fill, maxCalls, transaction);
            taken = source.taken;
        } finally {
            source.offer(0);
        }
        return taken;
    }

    /**
     * Step 109: stands in for the block that pushes energy, so a push runs through the same safe move code as a pull.
     * "Extracting" takes from the pushed amount. taken = FE that left the pushing block. 26.1 (step P9): journaled, so
     * a move that is rolled back gives its amount back.
     */
    static final class PushSource extends SnapshotJournal<Long> implements EnergyHandler {
        private int available;
        private int taken;

        void offer(int amount) {
            available = Math.max(0, amount);
            taken = 0;
        }

        @Override
        public int insert(int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        public int extract(int amount, TransactionContext transaction) {
            int n = Math.max(0, Math.min(amount, available));
            if (n > 0) {
                updateSnapshots(transaction);
                available -= n;
                taken += n;
            }
            return n;
        }

        @Override
        public long getAmountAsLong() {
            return available;
        }

        @Override
        public long getCapacityAsLong() {
            return (long) available + taken;
        }

        @Override
        protected Long createSnapshot() {
            return ((long) available << 32) | (taken & 0xFFFFFFFFL);
        }

        @Override
        protected void revertToSnapshot(Long snapshot) {
            available = (int) (snapshot >> 32);
            taken = (int) (long) snapshot;
        }
    }

    /**
     * FE the destination may still receive: the lower of the pull side's Fill destination to (fill, 0 = off) and the
     * destination's own Max stock (0 = off), minus what it holds. NO_LIMIT if neither is set; 0 or less when full.
     */
    private static long roomFor(ServerLevel level, Extractor extractor, PipeNetwork.Endpoint destination,
                                EnergyHandler target, int fill) {
        int stock = destination.maxStockForEnergy();
        int limit;
        if (fill > 0 && stock > 0) {
            limit = Math.min(fill, stock);
        } else if (fill > 0) {
            limit = fill;
        } else if (stock > 0) {
            limit = stock;
        } else {
            return NO_LIMIT;
        }
        extractor.calls++;
        try {
            return (long) limit - target.getAmountAsLong();
        } catch (RuntimeException e) {
            HandlerFailures.destination(level, destination, "energy", e); // threw while it was only being read
            return 0;
        }
    }

    /**
     * The even split (step 122: energy's only mode), one priority at a time: the offer is split evenly between the destinations of the highest priority
     * (starting at the remembered position, remainder +1 each in turn); what they can't take goes to the next pass and
     * then to the next priority. Fill / Max stock cap each share. Returns FE moved.
     */
    private static int splitEvenly(ServerLevel level, Extractor extractor, int sideIndex, EnergyHandler source,
                                   int offer, List<PipeNetwork.Endpoint> destinations, BlockPos sourcePos,
                                   boolean allowSelfFeed, int fill, int maxCalls,
                                   @Nullable TransactionContext outer) {
        int count = destinations.size();
        int remaining = offer;
        int moved = 0;
        int groupStart = 0;
        while (groupStart < count && remaining > 0 && extractor.calls < maxCalls) {
            int groupEnd = PipeNetwork.priorityEnd(destinations, groupStart);
            int size = groupEnd - groupStart;
            // One unit or one destination needs just the live acceptance check below.
            int eligible = size;
            if (remaining > 1 && size > 1) {
                eligible = 0;
                for (int i = groupStart; i < groupEnd; i++) {
                    PipeNetwork.Endpoint candidate = destinations.get(i);
                    if ((allowSelfFeed || !candidate.targetPos().equals(sourcePos)) && candidate.acceptsEnergy()) {
                        if (++eligible > remaining) {
                            break; // only the remainder matters once each share is below one
                        }
                    }
                }
            }
            int remembered = extractor.turn(RESOURCE, sideIndex, groupStart);
            int position = remembered >= groupStart && remembered < groupEnd ? remembered : groupStart;
            while (eligible > 0 && remaining > 0 && extractor.calls < maxCalls) {
                int base = remaining / eligible;
                int extra = remaining % eligible;
                int movedThisPass = 0;
                int nextPosition = position;
                boolean sourceEmpty = false;
                for (int k = 0; k < size && extractor.calls < maxCalls; k++) {
                    if (base == 0 && extra == 0) {
                        break;
                    }
                    int index = groupStart + (position - groupStart + k) % size;
                    PipeNetwork.Endpoint destination = destinations.get(index);
                    if ((!allowSelfFeed && destination.targetPos().equals(sourcePos)) || !destination.acceptsEnergy()) {
                        continue;
                    }
                    int share = base + (extra > 0 ? 1 : 0);
                    share = Math.min(share, extractor.routeCap(sideIndex, destination)); // step 84: route speed
                    if (share <= 0) {
                        continue;
                    }
                    EnergyHandler target = destination.energyHandler(level);
                    if (target == null || target == source) {
                        continue;
                    }
                    long room = roomFor(level, extractor, destination, target, fill);
                    if (room != NO_LIMIT) {
                        if (room <= 0) {
                            continue; // already holds enough; its share goes to the others
                        }
                        share = (int) Math.min(share, room);
                    }
                    int result = tryMove(level, extractor, sideIndex, source, share, target, destination, outer);
                    if (result < 0) {
                        sourceEmpty = true;
                        break;
                    }
                    // A refused extra is still available to the next peer at this priority.
                    if (result > base) {
                        extra--;
                        nextPosition = groupStart + (index - groupStart + 1) % size;
                    }
                    movedThisPass += result;
                }
                position = nextPosition;
                moved += movedThisPass;
                remaining -= movedThisPass;
                if (sourceEmpty || movedThisPass == 0) {
                    break; // nothing more to give, or nobody here takes more
                }
            }
            extractor.rememberTurn(RESOURCE, sideIndex, groupStart, position);
            groupStart = groupEnd;
        }
        return moved;
    }

    /**
     * One safe move of up to want FE into target. Returns FE that ended up in the target, 0 if it takes none, or -1 if
     * the source has nothing more to give.
     * <p>
     * 26.1 port (step P9): one transaction (nested in outer if a push is running inside another block's transaction):
     * insert into the target, take exactly that much from the source, commit only if both match. If the source has less
     * than the target took, the move is rolled back and tried once more with what the source has. Nothing is ever put
     * back (1.21.1: steps 186 / 190). A target that throws while inserting is rolled back and left alone a while (step
     * 185); one whose commit callback throws has already taken the energy (NeoForge applies a committed change first):
     * counted as moved, left alone a while. (Inside a push, a nested commit runs no callbacks; the pushing block's own
     * commit runs them, outside this code: STEP-LOG-27, P6.)
     */
    private static int tryMove(ServerLevel level, Extractor extractor, int sideIndex, EnergyHandler source, int want,
                               EnergyHandler target, PipeNetwork.Endpoint destination,
                               @Nullable TransactionContext outer) {
        if (outer == null) {
            return tryMoveInBatch(level, extractor, sideIndex, source, want, target, destination);
        }
        // A push: nested in the pushing block's transaction (a batch may be open around it; it isn't used here).
        for (int attempt = 0; attempt < 2 && want > 0; attempt++) {
            Transaction move = Transaction.open(outer);
            try {
                int accepted;
                try {
                    accepted = target.insert(want, move);
                } catch (RuntimeException e) {
                    HandlerFailures.destination(level, destination, "energy", e); // step 185: rolled back
                    return 0;
                }
                extractor.calls++;
                if (TransactionLeaks.closeLeaks(move.depth())) {
                    // Step P56: it left a transaction of its own open: rolled back (finally), left alone (P58: an hour).
                    HandlerFailures.destinationLeaked(level, destination, "energy");
                    return 0;
                }
                if (accepted > want) {
                    // Step P55: says it took more than it was offered: rolled back, left alone a while.
                    HandlerFailures.destination(level, destination, "energy", HandlerFailures.tookMore(accepted, want));
                    return 0;
                }
                if (accepted <= 0) {
                    return 0;
                }
                int extracted = source.extract(accepted, move);
                extractor.calls++;
                if (extracted != accepted) {
                    if (extracted <= 0) {
                        return -1; // the source has nothing more to give (rolled back)
                    }
                    want = Math.min(want, extracted); // it has less now: roll back, move only that much
                    continue;
                }
                extractor.addRouteSent(sideIndex, destination, accepted, move);
                destination.received(level.getGameTime(), move);
                try {
                    move.commit(); // nested: no callbacks run here, they run when the pushing block commits
                } catch (IllegalStateException e) {
                    // Step P55: the destination left a transaction of its own open on top of the move. Rolled back
                    // (finally), left alone a while; the pushing block's transaction stays usable.
                    if (!TransactionLeaks.closeLeaks(move.depth())) {
                        throw e;
                    }
                    HandlerFailures.destinationLeaked(level, destination, "energy"); // step P58
                    return 0;
                }
                return accepted;
            } finally {
                TransactionLeaks.closeQuietly(move); // rolls back unless committed (then it does nothing)
            }
        }
        return -1;
    }

    /** Step P10: tryMove for a pull side's own transfer: the move runs in the transfer's batch (MoveBatch). */
    private static int tryMoveInBatch(ServerLevel level, Extractor extractor, int sideIndex, EnergyHandler source, int want,
                                      EnergyHandler target, PipeNetwork.Endpoint destination) {
        MoveBatch batch = MoveBatch.MOVES;
        for (int attempt = 0; attempt < 2 && want > 0; attempt++) {
            TransactionContext move = batch.begin(false); // step P59: energy handlers are never a trusted pair
            boolean kept = false;
            boolean dirty = true; // step P59: until the destination is seen to take none
            try {
                int accepted;
                try {
                    accepted = target.insert(want, move);
                } catch (RuntimeException e) {
                    HandlerFailures.destination(level, destination, "energy", e); // step 185: rolled back
                    return 0;
                }
                if (batch.destinationLeftOpen()) {
                    // Step P56: it left a transaction of its own open: rolled back, left alone (step P58: an hour).
                    HandlerFailures.destinationLeaked(level, destination, "energy");
                    return 0;
                }
                extractor.calls++;
                if (accepted > want) {
                    // Step P55: says it took more than it was offered: rolled back, left alone a while.
                    HandlerFailures.destination(level, destination, "energy", HandlerFailures.tookMore(accepted, want));
                    return 0;
                }
                if (accepted <= 0) {
                    dirty = false;
                    return 0;
                }
                int extracted = source.extract(accepted, move);
                extractor.calls++;
                if (batch.sourceLeftOpen()) {
                    throw HandlerFailures.sourceLeftOpen(); // step P55 (move by move): rolled back, the side's run ends
                }
                if (extracted != accepted) {
                    if (extracted <= 0) {
                        return -1; // the source has nothing more to give (rolled back)
                    }
                    want = Math.min(want, extracted); // it has less now: roll back, move only that much
                    continue;
                }
                extractor.addRouteSent(sideIndex, destination, accepted, move);
                destination.received(level.getGameTime(), move);
                kept = true;
                boolean commitThrew = batch.keep();
                if (batch.leaked) {
                    // Step P55: a handler (source or destination) left a transaction open, so this move was rolled
                    // back. The side now goes move by move for a while, which names the block.
                    return 0;
                }
                if (commitThrew) {
                    // The change is already applied: the energy is in the destination. Leave it alone a while.
                    HandlerFailures.destination(level, destination, "energy", batch.commitError);
                }
                batch.keptMoved += accepted;
                return accepted;
            } finally {
                if (!kept) {
                    if (dirty) {
                        batch.abortMove();
                    } else {
                        batch.drop();
                    }
                }
            }
        }
        return -1;
    }
}
