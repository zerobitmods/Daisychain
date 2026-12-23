package com.daisychain.network;

import com.daisychain.block.Distribution;
import com.daisychain.block.PipeKind;
import com.daisychain.filter.ItemFilter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.material.Fluid;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.fluid.FluidResource;
import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import javax.annotation.Nullable;
import java.util.List;

/**
 * Moves fluid from one pulling side to the network's destinations (step 26).
 * 26.1 port (step P9): on NeoForge 26.1's fluid handlers directly. Every move is one transaction: fill the
 * destination, drain exactly that much of the same fluid from the source, commit only if both match; anything else
 * is rolled back, so no fluid is ever "in hand" and nothing needs putting back. (1.21.1: simulate, real drain, real
 * fill, put back what the destination didn't take.) Fluid is never created here.
 * Same order rules as items: highest priority first; Nearest / Farthest / Round robin within a priority.
 * Filters (step 27): the pull side's filter decides which fluids leave the source; a destination's insert filter
 * decides what it accepts.
 * Amounts (step 29), all in mB, same meaning as for items: Batch (max per transfer, capped by the upgrade), Keep in
 * source (leave this much of each fluid), Fill destination to (stop at this much of the fluid), the destination's
 * Max stock; a matching filter entry (Allow mode) can set its own. Counting a source or destination looks at every one
 * of its tanks once per transfer (cached); handlers with more tanks than max_slots_counted aren't counted (Keep: left
 * alone; Fill / Max stock: that destination gets nothing). Nothing here allocates except FluidStack copies per move.
 */
final class FluidTransfer {
    /** Which resource this class moves (per-resource settings and status bits, step 31). */
    private static final int RESOURCE = PipeKind.FLUIDS;
    /** roomFor result: neither the pull side's Fill nor the destination's Max stock limits this fluid. */
    private static final long NO_LIMIT = Long.MAX_VALUE;
    /** roomFor result: the destination has more tanks than may be counted, so it is skipped. */
    private static final long CANT_COUNT = Long.MIN_VALUE;
    /** The least a cauldron gives or takes, in mB. */
    private static final int BUCKET = 1000;

    private FluidTransfer() {
    }

    /**
     * Returns the mB moved. extractor.calls holds the handler calls this transfer made.
     * tierAmount = most mB this transfer may move (the upgrade's amount); sideBatch limits fluids that use the side's
     * values (0 = Max). keep / fill = the side's Keep in source / Fill destination to (0 = off). filter is null when the
     * side has no filter entries (every fluid passes). maxTanks caps the source tanks looked at; maxCounted is the most
     * tanks a handler may have and still be counted.
     */
    static int transfer(ServerLevel level, Extractor extractor, Direction side, List<PipeNetwork.Endpoint> destinations,
                        Distribution distribution, boolean allowSelfFeed, @Nullable ItemFilter filter, boolean deny,
                        int tierAmount, int sideBatch, int keep, int fill, int maxCounted, int maxTanks,
                        int maxCalls) {
        extractor.calls = 0;
        extractor.fillSkipped = false;
        extractor.fillChecked = false;
        if (destinations.isEmpty() || tierAmount <= 0) {
            return 0;
        }
        ResourceHandler<FluidResource> source = extractor.fluidSource(level, side);
        if (source == null) {
            return 0;
        }
        MoveBatch.flushGroup(); // step P61: the shared root is committed before another mod's handler is asked anything
        int allTanks = source.size();
        int tanks = Math.min(allTanks, maxTanks);
        extractor.calls++;
        BlockPos sourcePos = extractor.pos.relative(side);
        int sideIndex = side.get3DDataValue();
        boolean overrides = filter != null && !deny && filter.hasOverrides();
        boolean anyKeep = keep > 0 || (overrides && filter.hasKeepOverride());
        boolean anyFill = fill > 0 || (overrides && filter.hasFillOverride());
        // Remembered so the Pull side screen can say why nothing moves.
        if (anyKeep && allTanks > maxCounted) {
            extractor.keepPausedMask |= Extractor.statusBit(RESOURCE, sideIndex);
        } else {
            extractor.keepPausedMask &= ~Extractor.statusBit(RESOURCE, sideIndex);
        }
        if (overrides) {
            extractor.resetEntryCounts();
        }
        int tierLeft = tierAmount;
        int sideLeft = sideBatch > 0 ? Math.min(sideBatch, tierAmount) : tierAmount;
        int moved = 0;
        int cursor = sideIndex;
        int nextTank = extractor.firstTank(cursor, allTanks);
        for (int scanned = 0; scanned < tanks && tierLeft > 0 && extractor.calls < maxCalls; scanned++) {
            int tank = nextTank;
            nextTank = tank + 1 == allTanks ? 0 : tank + 1;
            FluidStack inTank = inTank(source, tank);
            extractor.calls++;
            if (inTank.isEmpty() || (filter != null && !filter.testFluid(inTank, deny))) {
                continue;
            }
            extractor.sawItems = true; // the source has something to give
            // Which amounts apply to this fluid: a matching filter entry's own, else the side's.
            int entry = overrides ? filter.entryForFluid(inTank) : -1;
            int entryBatch = ItemFilter.UNSET;
            int fluidKeep = keep;
            int fluidFill = fill;
            if (entry >= 0) {
                entryBatch = filter.number(entry, ItemFilter.BATCH);
                int entryKeep = filter.number(entry, ItemFilter.KEEP);
                int entryFill = filter.number(entry, ItemFilter.FILL);
                if (entryKeep != ItemFilter.UNSET) {
                    fluidKeep = entryKeep;
                }
                if (entryFill != ItemFilter.UNSET) {
                    fluidFill = entryFill;
                }
            }
            int limit;
            if (entryBatch != ItemFilter.UNSET) {
                int cap = entryBatch == 0 ? tierAmount : Math.min(entryBatch, tierAmount);
                limit = Math.min(tierLeft, cap - extractor.entryMoved[entry]);
            } else {
                limit = Math.min(tierLeft, sideLeft);
            }
            if (fluidKeep > 0) {
                long spare = spareAboveKeep(extractor, source, allTanks, inTank.getFluid(), fluidKeep, maxCounted);
                limit = (int) Math.min(limit, Math.max(0L, spare));
            }
            if (limit <= 0) {
                continue; // batch used up for this fluid, or nothing above "keep"
            }
            // Step P10: what the tank shows (P9 asked with a take that was rolled back: one more transaction per
            // move). A source that gives less moves what it gives (tryMove retries); one that gives none ends here.
            FluidStack offer = inTank.copyWithAmount(Math.min(inTank.getAmount(), limit)); // step 195: never past it
            int sent = distribution == Distribution.ROUND_ROBIN
                    ? splitRoundRobin(level, extractor, sideIndex, source, offer, destinations, sourcePos,
                            allowSelfFeed, fluidFill, maxCounted, maxCalls)
                    : sendInOrder(level, extractor, source, offer,
                            distribution == Distribution.FARTHEST ? extractor.farthestFirst() : destinations,
                            sourcePos, allowSelfFeed, fluidFill, maxCounted, maxCalls);
            if (sent > 0 && anyKeep) { // also for an entry with Keep 0: the count is per fluid, not per entry
                takenFromSource(extractor, inTank.getFluid(), sent);
            }
            moved += sent;
            tierLeft -= sent;
            if (entryBatch != ItemFilter.UNSET) {
                extractor.entryMoved[entry] += sent;
            } else {
                sideLeft -= sent;
            }
        }
        // Preserve normal tank order unless the scan was cut short by a work limit.
        extractor.rememberTank(cursor, tierLeft > 0 && (tanks < allTanks || extractor.calls >= maxCalls)
                ? nextTank : 0);
        // Remembered so the Pull side screen can say why a destination gets nothing.
        if (!anyFill) {
            extractor.fillPausedMask &= ~Extractor.statusBit(RESOURCE, sideIndex);
        } else if (extractor.fillChecked) {
            if (extractor.fillSkipped) {
                extractor.fillPausedMask |= Extractor.statusBit(RESOURCE, sideIndex);
            } else {
                extractor.fillPausedMask &= ~Extractor.statusBit(RESOURCE, sideIndex);
            }
        }
        return moved;
    }

    // ---------------------------------------------------------------- counting

    /**
     * mB of this fluid (any data) the source may still give without going below "keep". Counts the source once per
     * fluid per transfer (each tank looked at is one call). Too many tanks to count: 0 (left alone, never over-pulled).
     */
    private static long spareAboveKeep(Extractor extractor, ResourceHandler<FluidResource> source, int tanks, Fluid fluid,
                                       int keep, int maxCounted) {
        StockCounts counts = extractor.sourceCounts();
        int cached = counts.find(null, fluid);
        if (cached >= 0) {
            return counts.total(cached) - keep;
        }
        if (tanks > maxCounted) {
            return 0;
        }
        long total = amountOf(source, tanks, fluid);
        extractor.calls += tanks;
        counts.remember(null, fluid, total, null);
        return total - keep;
    }

    /** mB of this fluid (any data) in the handler's first tanks: one look per tank, counted by the callers. */
    private static long amountOf(ResourceHandler<FluidResource> handler, int tanks, Fluid fluid) {
        long total = 0;
        for (int i = 0; i < tanks; i++) {
            FluidResource resource = handler.getResource(i);
            if (!resource.isEmpty() && resource.getFluid() == fluid) {
                total = StockCounts.addAmount(total, handler.getAmountAsLong(i));
            }
        }
        return total;
    }

    /** 26.1 (step P9): what 1.21.1's getFluidInTank answered (a copy). */
    private static FluidStack inTank(ResourceHandler<FluidResource> handler, int tank) {
        FluidResource resource = handler.getResource(tank);
        return resource.isEmpty() ? FluidStack.EMPTY : resource.toStack(handler.getAmountAsInt(tank));
    }

    /** Keeps the counted source total right after fluid really left it. */
    private static void takenFromSource(Extractor extractor, Fluid fluid, int amount) {
        extractor.sourceCounts().adjust(null, fluid, -amount);
    }

    /**
     * mB of this fluid the destination may still receive: the lower of the pull side's Fill destination to (fill,
     * 0 = off) and the destination's own Max stock (0 = off). NO_LIMIT if neither is set; 0 or less when full;
     * CANT_COUNT when it has too many tanks to count. Remembers on the destination whether its Max stock had to skip it.
     */
    private static long roomFor(ServerLevel level, Extractor extractor, PipeNetwork.Endpoint destination,
                                ResourceHandler<FluidResource> target, FluidStack offer, int fill, int maxCounted) {
        int stock = destination.maxStockForFluid(offer);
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
        long room;
        try {
            room = roomBelow(extractor, target, offer.getFluid(), limit, maxCounted, destination.targetPos());
        } catch (RuntimeException e) {
            HandlerFailures.destination(level, destination, "fluid", e); // threw while it was only being counted
            return 0;
        }
        if (stock > 0) {
            destination.setStockSkipped(RESOURCE, room == CANT_COUNT);
        }
        return room;
    }

    /** limit minus what the destination already holds of this fluid (any data), counted once per transfer. */
    private static long roomBelow(Extractor extractor, ResourceHandler<FluidResource> target, Fluid fluid, int limit,
                                  int maxCounted, BlockPos place) {
        extractor.fillChecked = true;
        StockCounts counts = extractor.destinationCounts();
        int cached = counts.find(target, fluid);
        if (cached >= 0) {
            return limit - counts.total(cached);
        }
        int tanks = target.size();
        if (tanks > maxCounted) {
            extractor.fillSkipped = true;
            return CANT_COUNT;
        }
        long total = amountOf(target, tanks, fluid);
        extractor.calls += tanks + 1;
        counts.remember(target, fluid, total, place);
        return limit - total;
    }

    /** Keeps the counted destination total right after fluid really went in. */
    private static void addedToTarget(ServerLevel level, Extractor extractor, PipeNetwork.Endpoint destination,
                                      ResourceHandler<FluidResource> target, Fluid fluid, int amount) {
        extractor.destinationCounts().added(level, target, fluid, amount, destination.targetPos());
    }

    // ---------------------------------------------------------------- sending

    /** Nearest / farthest first: fill destinations in order until the offer is used up. Returns mB moved. */
    private static int sendInOrder(ServerLevel level, Extractor extractor, ResourceHandler<FluidResource> source,
                                   FluidStack offer,
                                   List<PipeNetwork.Endpoint> ordered, BlockPos sourcePos, boolean allowSelfFeed,
                                   int fill, int maxCounted, int maxCalls) {
        int remaining = offer.getAmount();
        int moved = 0;
        for (int i = 0; i < ordered.size() && remaining > 0 && extractor.calls < maxCalls; i++) {
            PipeNetwork.Endpoint destination = ordered.get(i);
            ResourceHandler<FluidResource> target = usableTarget(level, destination, sourcePos, allowSelfFeed, offer);
            if (target == null) {
                continue;
            }
            int want = remaining;
            long room = roomFor(level, extractor, destination, target, offer, fill, maxCounted);
            if (room != NO_LIMIT) {
                if (room <= 0) {
                    continue; // already holds enough (or can't be counted)
                }
                want = (int) Math.min(want, room);
            }
            int result = tryMove(level, extractor, source, offer, want, target, destination);
            if (result < 0) {
                break; // the source no longer has it
            }
            if (result > 0 && room != NO_LIMIT) {
                addedToTarget(level, extractor, destination, target, offer.getFluid(), result);
            }
            moved += result;
            remaining -= result;
        }
        return moved;
    }

    /**
     * Round robin, one priority at a time: the offer is split evenly between the destinations of the highest priority
     * (starting at the remembered position, remainder +1 each in turn); what they can't take goes to the next pass and
     * then to the next priority. Fill / Max stock cap each share. Returns mB moved.
     */
    private static int splitRoundRobin(ServerLevel level, Extractor extractor, int sideIndex,
                                       ResourceHandler<FluidResource> source,
                                       FluidStack offer, List<PipeNetwork.Endpoint> destinations, BlockPos sourcePos,
                                       boolean allowSelfFeed, int fill, int maxCounted, int maxCalls) {
        int count = destinations.size();
        int remaining = offer.getAmount();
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
                    PipeNetwork.Endpoint destination = destinations.get(i);
                    if ((allowSelfFeed || !destination.targetPos().equals(sourcePos)) && destination.acceptsFluid(offer)) {
                        if (++eligible > remaining) {
                            break; // only the remainder matters once each share is below one
                        }
                    }
                }
            }
            int remembered = extractor.turn(RESOURCE, sideIndex, groupStart);
            int position = remembered >= groupStart && remembered < groupEnd ? remembered : groupStart;
            int groupMoved = 0;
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
                    if ((!allowSelfFeed && destination.targetPos().equals(sourcePos)) || !destination.acceptsFluid(offer)) {
                        continue;
                    }
                    int share = base + (extra > 0 ? 1 : 0);
                    ResourceHandler<FluidResource> target = destination.fluidHandler(level);
                    if (target == null) {
                        continue;
                    }
                    long room = roomFor(level, extractor, destination, target, offer, fill, maxCounted);
                    if (room != NO_LIMIT) {
                        if (room <= 0) {
                            continue; // already holds enough (or can't be counted); its share goes to the others
                        }
                        share = (int) Math.min(share, room);
                    }
                    int result = tryMove(level, extractor, source, offer, share, target, destination);
                    if (result < 0) {
                        sourceEmpty = true;
                        break;
                    }
                    if (result > 0 && room != NO_LIMIT) {
                        addedToTarget(level, extractor, destination, target, offer.getFluid(), result);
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
                groupMoved += movedThisPass;
                remaining -= movedThisPass;
                if (sourceEmpty || movedThisPass == 0) {
                    break; // nothing more to give, or nobody here takes more
                }
            }
            if (groupMoved == 0 && eligible > 1 && remaining / eligible < BUCKET) {
                // Nobody took a share of less than a bucket, or the source gives no less: cauldrons only move whole
                // buckets. Offer everything to each in turn instead; the turn moves on, so they still alternate.
                int from = position;
                for (int k = 0; k < size && remaining > 0 && extractor.calls < maxCalls; k++) {
                    int index = groupStart + (from - groupStart + k) % size;
                    PipeNetwork.Endpoint destination = destinations.get(index);
                    ResourceHandler<FluidResource> target = usableTarget(level, destination, sourcePos, allowSelfFeed,
                            offer);
                    if (target == null) {
                        continue;
                    }
                    int want = remaining;
                    long room = roomFor(level, extractor, destination, target, offer, fill, maxCounted);
                    if (room != NO_LIMIT) {
                        if (room <= 0) {
                            continue;
                        }
                        want = (int) Math.min(want, room);
                    }
                    int result = tryMove(level, extractor, source, offer, want, target, destination);
                    if (result < 0) {
                        break;
                    }
                    if (result == 0) {
                        continue;
                    }
                    if (room != NO_LIMIT) {
                        addedToTarget(level, extractor, destination, target, offer.getFluid(), result);
                    }
                    moved += result;
                    remaining -= result;
                    position = groupStart + (index - groupStart + 1) % size;
                }
            }
            extractor.rememberTurn(RESOURCE, sideIndex, groupStart, position);
            groupStart = groupEnd;
        }
        return moved;
    }

    @Nullable
    private static ResourceHandler<FluidResource> usableTarget(ServerLevel level, PipeNetwork.Endpoint destination, BlockPos sourcePos,
                                              boolean allowSelfFeed, FluidStack offer) {
        if ((!allowSelfFeed && destination.targetPos().equals(sourcePos)) || !destination.acceptsFluid(offer)) {
            return null;
        }
        return destination.fluidHandler(level);
    }

    /**
     * One safe move of up to want mB of offer's fluid into target. Returns mB that ended up in the target, 0 if it takes
     * none (or the source won't give this little), or -1 if the source no longer has the fluid.
     * <p>
     * 26.1 port (step P9): one transaction: fill the target, drain exactly that much of the same fluid from the source,
     * commit only if both match. If the source has less than the target took, the move is rolled back and tried once
     * more with what the source has. Anything else rolls back: nothing moved, nothing to put back (1.21.1 put fluid
     * back into the source, then into other destinations: steps 186 / 190). A 26.1 source is told which fluid to give
     * (step 195). A target that throws while filling is rolled back and left alone a while (step 185); one whose commit
     * callback throws has already taken the fluid (NeoForge applies a committed change first): counted as moved, left
     * alone a while. Calls: one per fill and one per drain. Step P10: the move's transaction is part of the transfer's
     * batch (MoveBatch) and becomes final with the others when the transfer ends.
     */
    private static int tryMove(ServerLevel level, Extractor extractor, ResourceHandler<FluidResource> source,
                               FluidStack offer, int want, ResourceHandler<FluidResource> target,
                               PipeNetwork.Endpoint destination) {
        FluidResource resource = FluidResource.of(offer);
        MoveBatch batch = MoveBatch.MOVES;
        boolean gaveNone = false;
        for (int attempt = 0; attempt < 2 && want > 0; attempt++) {
            TransactionContext move = batch.begin(false);
            boolean kept = false;
            boolean dirty = true; // step P59: until the destination is seen to take none
            try {
                int filled;
                try {
                    filled = target.insert(resource, want, move);
                } catch (RuntimeException e) {
                    HandlerFailures.destination(level, destination, "fluid", e); // step 185: rolled back
                    return 0;
                }
                if (batch.destinationLeftOpen()) {
                    // Step P56: it left a transaction of its own open: rolled back, left alone (step P58: an hour).
                    HandlerFailures.destinationLeaked(level, destination, "fluid");
                    return 0;
                }
                if (filled > want) {
                    // Step P55: says it took more than it was offered: rolled back, left alone a while.
                    HandlerFailures.destination(level, destination, "fluid", HandlerFailures.tookMore(filled, want));
                    return 0;
                }
                extractor.calls++;
                if (filled <= 0) {
                    dirty = false;
                    return 0;
                }
                int drained = source.extract(resource, filled, move);
                extractor.calls++;
                if (batch.sourceLeftOpen()) {
                    throw HandlerFailures.sourceLeftOpen(); // step P55 (move by move): rolled back, the side's run ends
                }
                if (drained != filled) {
                    if (drained <= 0) {
                        gaveNone = true; // it no longer has it, or won't give it (rolled back)
                        break;
                    }
                    want = Math.min(want, drained); // the source gives less: roll back, move only that much
                    continue;
                }
                kept = true;
                destination.received(level.getGameTime(), move);
                boolean commitThrew = batch.keep();
                if (batch.leaked) {
                    // Step P55: a handler (source or destination) left a transaction open, so this move was rolled
                    // back. The side now goes move by move for a while, which names the block.
                    return 0;
                }
                if (commitThrew) {
                    // The change is already applied: the fluid is in the destination. Leave it alone a while.
                    HandlerFailures.destination(level, destination, "fluid", batch.commitError);
                }
                batch.keptMoved += filled;
                return filled;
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
        // A cauldron only gives a whole bucket. If it still would, this destination just can't take that much: the ones
        // behind it get their turn.
        return gaveNone && stillGives(extractor, source, resource, offer.getAmount()) ? 0 : -1;
    }

    /** Whether the source gives any of this fluid when asked for amount, with a take that is rolled back. One call. */
    private static boolean stillGives(Extractor extractor, ResourceHandler<FluidResource> source,
                                      FluidResource resource, int amount) {
        extractor.calls++;
        Transaction trial = MoveBatch.MOVES.trial();
        boolean gives;
        try {
            gives = source.extract(resource, amount, trial) > 0;
        } finally {
            MoveBatch.MOVES.closeTrial(trial); // step P55: also closes what the source left open
        }
        return gives && !MoveBatch.MOVES.sourceLeaked; // step P58
    }
}
