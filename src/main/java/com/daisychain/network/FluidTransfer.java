package com.daisychain.network;

import com.daisychain.Compat;
import com.daisychain.Daisychain;
import com.daisychain.block.Distribution;
import com.daisychain.block.PipeKind;
import com.daisychain.filter.ItemFilter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.material.Fluid;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandler.FluidAction;

import javax.annotation.Nullable;
import java.util.List;

/**
 * Moves fluid from one pulling side to the network's destinations (step 26).
 * Every move is: simulate drain, simulate fill, real drain of what the destination accepted, real fill of exactly
 * what was drained. Anything a destination refuses after promising to take it goes back to the source, then to the
 * other destinations. Fluid is never created here.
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

    private static boolean warnedAboutLeftover;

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
        IFluidHandler source = extractor.fluidSource(level, side);
        if (source == null) {
            return 0;
        }
        int allTanks = source.getTanks();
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
            FluidStack inTank = source.getFluidInTank(tank);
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
            FluidStack offer = source.drain(Compat.withAmount(inTank, limit), FluidAction.SIMULATE);
            extractor.calls++;
            if (offer.isEmpty() || !Compat.sameFluidSameData(offer, inTank)) {
                continue;
            }
            if (offer.getAmount() > limit) {
                offer = Compat.withAmount(offer, limit); // step F118 (195): a source offering more than asked can't pass the limit
            }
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
    private static long spareAboveKeep(Extractor extractor, IFluidHandler source, int tanks, Fluid fluid, int keep,
                                       int maxCounted) {
        StockCounts counts = extractor.sourceCounts();
        int cached = counts.find(null, fluid);
        if (cached >= 0) {
            return counts.total(cached) - keep;
        }
        if (tanks > maxCounted) {
            return 0;
        }
        long total = 0;
        for (int i = 0; i < tanks; i++) {
            FluidStack inTank = source.getFluidInTank(i);
            if (!inTank.isEmpty() && inTank.getFluid() == fluid) {
                total += inTank.getAmount();
            }
        }
        extractor.calls += tanks;
        counts.remember(null, fluid, total, null);
        return total - keep;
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
                                IFluidHandler target, FluidStack offer, int fill, int maxCounted) {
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
    private static long roomBelow(Extractor extractor, IFluidHandler target, Fluid fluid, int limit, int maxCounted,
                                  BlockPos place) {
        extractor.fillChecked = true;
        StockCounts counts = extractor.destinationCounts();
        int cached = counts.find(target, fluid);
        if (cached >= 0) {
            return limit - counts.total(cached);
        }
        int tanks = target.getTanks();
        if (tanks > maxCounted) {
            extractor.fillSkipped = true;
            return CANT_COUNT;
        }
        long total = 0;
        for (int i = 0; i < tanks; i++) {
            FluidStack inTank = target.getFluidInTank(i);
            if (!inTank.isEmpty() && inTank.getFluid() == fluid) {
                total += inTank.getAmount();
            }
        }
        extractor.calls += tanks + 1;
        counts.remember(target, fluid, total, place);
        return limit - total;
    }

    /** Keeps the counted destination total right after fluid really went in. */
    private static void addedToTarget(ServerLevel level, Extractor extractor, PipeNetwork.Endpoint destination,
                                      IFluidHandler target, Fluid fluid, int amount) {
        extractor.destinationCounts().added(level, target, fluid, amount, destination.targetPos());
    }

    // ---------------------------------------------------------------- sending

    /** Nearest / farthest first: fill destinations in order until the offer is used up. Returns mB moved. */
    private static int sendInOrder(ServerLevel level, Extractor extractor, IFluidHandler source, FluidStack offer,
                                   List<PipeNetwork.Endpoint> ordered, BlockPos sourcePos, boolean allowSelfFeed,
                                   int fill, int maxCounted, int maxCalls) {
        int remaining = offer.getAmount();
        int moved = 0;
        for (int i = 0; i < ordered.size() && remaining > 0 && extractor.calls < maxCalls; i++) {
            PipeNetwork.Endpoint destination = ordered.get(i);
            IFluidHandler target = usableTarget(level, destination, sourcePos, allowSelfFeed, offer);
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
            int result = tryMove(level, extractor, source, offer, want, target, destination, ordered);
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
    private static int splitRoundRobin(ServerLevel level, Extractor extractor, int sideIndex, IFluidHandler source,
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
                    IFluidHandler target = destination.fluidHandler(level);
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
                    int result = tryMove(level, extractor, source, offer, share, target, destination, destinations);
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
                    IFluidHandler target = usableTarget(level, destination, sourcePos, allowSelfFeed, offer);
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
                    int result = tryMove(level, extractor, source, offer, want, target, destination, destinations);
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
    private static IFluidHandler usableTarget(ServerLevel level, PipeNetwork.Endpoint destination, BlockPos sourcePos,
                                              boolean allowSelfFeed, FluidStack offer) {
        if ((!allowSelfFeed && destination.targetPos().equals(sourcePos)) || !destination.acceptsFluid(offer)) {
            return null;
        }
        return destination.fluidHandler(level);
    }

    /**
     * One safe move of up to most mB of offer's fluid into target. Returns mB that ended up in the target, 0 if it takes
     * none (or the source won't give this little), or -1 if the source no longer has the fluid. Step F109: if the
     * target's handler throws, any fluid already drained is put back, the destination is left alone for a while
     * (HandlerFailures) and this answers 0.
     */
    private static int tryMove(ServerLevel level, Extractor extractor, IFluidHandler source, FluidStack offer,
                               int most, IFluidHandler target, PipeNetwork.Endpoint destination,
                               List<PipeNetwork.Endpoint> others) {
        FluidStack want = Compat.withAmount(offer, most);
        int accepted;
        try {
            accepted = target.fill(want, FluidAction.SIMULATE);
        } catch (RuntimeException e) {
            HandlerFailures.destination(level, destination, "fluid", e);
            return 0;
        }
        extractor.calls++;
        if (accepted <= 0) {
            return 0;
        }
        FluidStack drained = source.drain(Compat.withAmount(want, Math.min(accepted, want.getAmount())), FluidAction.EXECUTE);
        extractor.calls++;
        if (drained.isEmpty()) {
            // A cauldron only gives a whole bucket. If it still would, this destination just can't take that much: the
            // ones behind it get their turn.
            extractor.calls++;
            return source.drain(offer, FluidAction.SIMULATE).isEmpty() ? -1 : 0;
        }
        if (!Compat.sameFluidSameData(drained, want)) {
            // Step F118 (195): the source gave another fluid than it offered: it goes back, the filters never checked it.
            putBack(extractor, source, drained, target, others);
            return -1;
        }
        int filled;
        try {
            filled = target.fill(drained.copy(), FluidAction.EXECUTE);
        } catch (RuntimeException e) {
            extractor.calls++;
            HandlerFailures.destination(level, destination, "fluid", e); // first, so putBack skips it
            putBack(extractor, source, drained, target, others);
            return 0;
        }
        extractor.calls++;
        if (filled > 0) destination.received(level.getGameTime());
        if (filled >= drained.getAmount()) {
            return drained.getAmount();
        }
        // The destination took less than it promised: put the rest back where it came from (or somewhere else).
        putBack(extractor, source, Compat.withAmount(drained, drained.getAmount() - Math.max(0, filled)), target, others);
        return Math.max(0, filled);
    }

    /**
     * Returns fluid that was drained but not accepted: first into the source, then into any other destination.
     * Only a source and every destination refusing fluid they just offered or promised could leave some over; that is
     * logged (fluid can't be dropped as an item).
     */
    private static void putBack(Extractor extractor, IFluidHandler source, FluidStack rest, IFluidHandler failed,
                                List<PipeNetwork.Endpoint> others) {
        // Step F110 (port of 186 and 190): clamped (a handler answering more than it was given can't grow what is left).
        // First into destinations that take this fluid; only if some is still left, into the others (switched off,
        // redstone-blocked or filtered against it) rather than lose it. Never back through the source or the failed one.
        // Step F136: each fill is guarded, so a handler that throws here can't stop the rest going to the next one.
        try {
            extractor.calls++;
            rest.shrink(Math.max(0, Math.min(rest.getAmount(), source.fill(rest.copy(), FluidAction.EXECUTE))));
        } catch (RuntimeException e) {
            HandlerFailures.putBackSource(extractor, e);
        }
        if (rest.isEmpty()) {
            return;
        }
        if (extractor.data != null && extractor.data.getLevel() instanceof ServerLevel level) {
            for (int pass = 0; pass < 2 && !rest.isEmpty(); pass++) {
                for (int i = 0; i < others.size() && !rest.isEmpty(); i++) {
                    PipeNetwork.Endpoint endpoint = others.get(i);
                    if (endpoint.acceptsFluid(rest) != (pass == 0)) {
                        continue; // pass 0: the ones that take it; pass 1: the rest, as a last resort
                    }
                    IFluidHandler other = endpoint.fluidHandler(level);
                    if (other != null && other != failed && other != source) {
                        try {
                            extractor.calls++;
                            rest.shrink(Math.max(0, Math.min(rest.getAmount(),
                                    other.fill(rest.copy(), FluidAction.EXECUTE))));
                        } catch (RuntimeException e) {
                            HandlerFailures.destination(level, endpoint, "fluid", e);
                        }
                    }
                }
            }
        }
        if (!rest.isEmpty() && !warnedAboutLeftover) {
            warnedAboutLeftover = true;
            Daisychain.LOGGER.warn("Fluid handlers near {} refused {} mB of {} they had offered or accepted in "
                    + "simulation; nothing would take it back.", extractor.pos, rest.getAmount(),
                    rest.getDisplayName().getString());
        }
    }
}
