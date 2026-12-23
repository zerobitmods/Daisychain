package com.daisychain.network;

import com.daisychain.Daisychain;
import com.daisychain.block.Distribution;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeKind;
import com.daisychain.filter.ItemFilter;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

import javax.annotation.Nullable;
import java.util.List;
import java.util.function.Consumer;

/**
 * Moves items from one pulling side to the network's destinations.
 * Every move is: simulate extract, simulate insert, real extract, real insert of exactly what was
 * extracted. Anything a destination refuses after promising to take it goes back to the source.
 * Items are never created or deleted here.
 */
final class ItemTransfer {
    /** Which resource this class moves (per-resource settings and status bits, step 31). */
    private static final int RESOURCE = PipeKind.ITEMS;
    /** tryMove result: the source no longer had the items. */
    private static final int SOURCE_CHANGED = -1;
    /** roomBelowFill result: the destination has more slots than may be counted, so it is skipped. */
    private static final int CANT_COUNT = Integer.MIN_VALUE;
    /** roomFor result: neither the pull side's Fill nor the destination's Max stock limits this item. */
    private static final int NO_LIMIT = Integer.MAX_VALUE;
    /**
     * Step 113: destinations with more slots than this (a double chest) start each insert at the slot where the last
     * stack fitted (PipeNetwork.TargetCaps.itemSlotHint) instead of at slot 0, so a big storage isn't walked past
     * hundreds of full slots for every stack. Smaller inventories keep filling from the first slot, like a hopper
     * (within one transfer, slots already known full or holding another item are skipped: step 139).
     */
    private static final int HINT_MIN_SLOTS = 54;

    private static boolean warnedAboutDrop;
    /** Step 139: the last Extractor.itemTransferId handed out (server thread only). 0 is never used. */
    private static int lastTransferId;

    // Saved only at a budget stop. Each pull side owns its own sweep, even if another
    // extractor moves the shared insertion hint in between. Never retain a machine here.
    record Scan(ItemStack item, int destination, @Nullable java.lang.ref.WeakReference<Object> handler,
                int slots, int nextSlot, int left) {
        static Scan at(ItemStack offer, int destination) {
            return new Scan(offer.copyWithCount(1), destination, null, 0, 0, 0);
        }

        boolean resumes(int index, Object target, int size) {
            return index == destination && handler != null && handler.get() == target && slots == size;
        }
    }

    private ItemTransfer() {
    }

    /**
     * Returns the number of items moved. extractor.calls holds the inventory calls this transfer made.
     * filter is null when the side has no filter entries (everything passes).
     * keep > 0 leaves at least that many of each kind of item in the source; maxCounted is the biggest inventory
     * (in slots) that may be counted for it. Bigger inventories are left alone.
     * fill > 0 stops sending an item to a destination once it holds that many of it (any data). Destinations with more
     * than maxCounted slots can't be counted and get nothing while fill is on (never overfilled).
     * tierItems is the most items one transfer may move (the upgrade's amount). sideBatch (0 = Max) limits the items
     * that use the side's values; a filter entry with its own Batch / Keep / Fill (Allow mode only) uses those instead
     * for the items it matches (ItemFilter.entryFor), each entry's batch counted separately.
     */
    static int transfer(ServerLevel level, Extractor extractor, Direction side, List<PipeNetwork.Endpoint> destinations,
                        Distribution distribution, boolean allowSelfFeed, @Nullable ItemFilter filter, boolean deny,
                        int tierItems, int sideBatch, int keep, int fill, int maxCounted, int maxSlots,
                        int maxCalls) {
        extractor.calls = 0;
        lastTransferId = lastTransferId == Integer.MAX_VALUE ? 1 : lastTransferId + 1;
        extractor.itemTransferId = lastTransferId; // step 139: what earlier transfers learned about slots is forgotten
        extractor.fillSkipped = false;
        extractor.fillChecked = false;
        int destinationCount = destinations.size();
        if (destinationCount == 0) {
            return 0;
        }
        IItemHandler source = extractor.source(level, side);
        if (source == null) {
            return 0;
        }
        int slots = source.getSlots();
        if (slots <= 0) {
            return 0;
        }
        BlockPos sourcePos = extractor.pos.relative(side);
        int sideIndex = side.get3DDataValue();
        boolean overrides = filter != null && !deny && filter.hasOverrides();
        boolean anyKeep = keep > 0 || (overrides && filter.hasKeepOverride());
        boolean anyFill = fill > 0 || (overrides && filter.hasFillOverride());
        // Remembered so the Pull side screen can say why nothing moves.
        if (anyKeep && slots > maxCounted) {
            extractor.keepPausedMask |= Extractor.statusBit(RESOURCE, sideIndex);
        } else {
            extractor.keepPausedMask &= ~Extractor.statusBit(RESOURCE, sideIndex);
        }
        boolean roundRobin = distribution == Distribution.ROUND_ROBIN;
        boolean farthestFirst = distribution == Distribution.FARTHEST;

        int start = Math.floorMod(extractor.slotCursor[sideIndex], slots);
        Scan pending = extractor.itemScans[sideIndex];
        extractor.itemScans[sideIndex] = null;
        int slotLimit = Math.min(slots, maxSlots);
        int tierLeft = tierItems;
        int sideLeft = sideBatch > 0 ? Math.min(sideBatch, tierItems) : tierItems;
        if (overrides) {
            extractor.resetEntryCounts();
        }
        int moved = 0;
        // An item every destination has just refused (whatever the count): other slots holding it needn't ask them
        // again.
        ItemStack nobodyTakes = null;
        int slot = start;
        int scanned = 0;

        while (scanned < slotLimit && tierLeft > 0 && (sideLeft > 0 || overrides) && extractor.calls < maxCalls) {
            slot = scanned >= slots - start ? scanned - (slots - start) : start + scanned;
            if (filter != null) {
                // Look first (one cheap call), so slots the filter rejects never get a simulated extract.
                ItemStack present = source.getStackInSlot(slot);
                extractor.calls++;
                if (present.isEmpty() || !filter.test(present, deny)) {
                    scanned++;
                    continue;
                }
            }
            ItemStack offer = source.extractItem(slot, overrides ? tierLeft : Math.min(tierLeft, sideLeft), true);
            extractor.calls++;
            if (offer.isEmpty() || (filter != null && !filter.test(offer, deny))) {
                scanned++;
                continue;
            }
            extractor.sawItems = true;
            if (nobodyTakes != null && ItemStack.isSameItemSameComponents(nobodyTakes, offer)) {
                scanned++;
                continue;
            }
            // Which numbers apply to this item: a matching filter entry's own, else the side's.
            int entry = overrides ? filter.entryFor(offer) : -1;
            int entryBatch = ItemFilter.UNSET;
            int itemKeep = keep;
            int itemFill = fill;
            if (entry >= 0) {
                entryBatch = filter.number(entry, ItemFilter.BATCH);
                int entryKeep = filter.number(entry, ItemFilter.KEEP);
                int entryFill = filter.number(entry, ItemFilter.FILL);
                if (entryKeep != ItemFilter.UNSET) {
                    itemKeep = entryKeep;
                }
                if (entryFill != ItemFilter.UNSET) {
                    itemFill = entryFill;
                }
            }
            int limit;
            if (entryBatch != ItemFilter.UNSET) {
                int cap = entryBatch == 0 ? tierItems : Math.min(entryBatch, tierItems);
                limit = Math.min(tierLeft, cap - extractor.entryMoved[entry]);
            } else {
                limit = Math.min(tierLeft, sideLeft);
            }
            if (limit <= 0) {
                scanned++; // this item's batch is used up for this transfer
                continue;
            }
            if (itemKeep > 0) {
                // Only the items above the "keep" amount may leave.
                int spare = spareAboveKeep(extractor, source, slots, offer.getItem(), itemKeep, maxCounted);
                if (spare <= 0) {
                    scanned++;
                    continue;
                }
                limit = Math.min(limit, spare);
            }
            if (offer.getCount() > limit) {
                offer = offer.copyWithCount(limit); // the simulation allowed more, so less is fine too
            }
            Item movedItem = offer.getItem();
            Scan resume = pending != null && scanned == 0 && ItemStack.isSameItemSameComponents(pending.item, offer)
                    ? pending : null;
            int movedFromSlot = roundRobin
                    ? splitRoundRobin(level, extractor, sideIndex, resume, source, slot, offer, destinations, sourcePos,
                            allowSelfFeed, limit, itemFill, maxCounted, maxCalls)
                    : sendInOrder(level, extractor, sideIndex, resume, source, slot, offer, destinations, sourcePos,
                            allowSelfFeed, farthestFirst, limit, itemFill, maxCounted, maxCalls);
            if (movedFromSlot < 0) {
                scanned++; // the source changed under us; move on
                continue;
            }
            if (anyKeep && movedFromSlot > 0) { // also for an entry with Keep 0: the count is per item, not per entry
                takenFromSource(extractor, movedItem, movedFromSlot);
            }
            moved += movedFromSlot;
            tierLeft -= movedFromSlot;
            if (entryBatch != ItemFilter.UNSET) {
                extractor.entryMoved[entry] += movedFromSlot;
            } else {
                sideLeft -= movedFromSlot;
            }
            if (extractor.itemScans[sideIndex] != null) {
                break; // finish this slot's destination sweep next time
            }
            if (movedFromSlot == 0 && resume == null && extractor.calls < maxCalls) {
                nobodyTakes = offer; // every destination was asked, not just the ones a resumed or cut sweep got to
            }
            if (tierLeft > 0 && (sideLeft > 0 || overrides)) {
                scanned++;
            }
        }
        // Only a complete, unfiltered simulation proves all subsequent rules have nothing to take.
        extractor.emptyItemScan = scanned == slots && filter == null && !extractor.sawItems
                && sideBatch == 0 && moved == 0;
        // Continue where we stopped next time, so big storages are worked through over time.
        extractor.slotCursor[sideIndex] = (int) (((long) start + scanned) % slots);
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

    /**
     * How many more of this item the destination may receive before it holds "fill" (can be 0 or less: full).
     * Counts the destination once per (destination, item) per transfer; each slot looked at is one inventory call.
     * Returns CANT_COUNT if the destination has more slots than maxCounted.
     */
    private static int roomBelowFill(Extractor extractor, IItemHandler target, Item item, int fill, int maxCounted,
                                     BlockPos place) {
        extractor.fillChecked = true;
        StockCounts counts = extractor.destinationCounts();
        int cached = counts.find(target, item);
        if (cached >= 0) {
            return (int) Math.max(0L, fill - counts.total(cached));
        }
        int slots = target.getSlots();
        if (slots > maxCounted) {
            extractor.fillSkipped = true;
            return CANT_COUNT;
        }
        long total = 0;
        for (int i = 0; i < slots; i++) {
            ItemStack stack = target.getStackInSlot(i);
            if (stack.is(item)) {
                total += stack.getCount();
            }
        }
        extractor.calls += slots;
        counts.remember(target, item, total, place);
        return (int) Math.max(0L, fill - total);
    }

    /**
     * How many more of this item the destination may receive: the lower of the pull side's Fill destination to
     * (fill, 0 = off) and the destination's own Max stock for the item (0 = off). NO_LIMIT if neither is set;
     * can be 0 or less (full) or CANT_COUNT (the destination is too big to count, so it gets nothing).
     * Remembers on the destination whether its Max stock had to skip it, for its screen's notice.
     */
    private static int roomFor(ServerLevel level, Extractor extractor, PipeNetwork.Endpoint destination,
                               IItemHandler target, ItemStack offer, int fill, int maxCounted) {
        int stock = destination.maxStockFor(offer);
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
        int room;
        try {
            room = roomBelowFill(extractor, target, offer.getItem(), limit, maxCounted, destination.targetPos());
        } catch (RuntimeException e) {
            HandlerFailures.destination(level, destination, "items", e); // threw while it was only being counted
            return 0;
        }
        if (stock > 0) {
            destination.setStockSkipped(RESOURCE, room == CANT_COUNT);
        }
        return room;
    }

    /** Keeps the counted destination total right after items really went in. */
    private static void addedToTarget(ServerLevel level, Extractor extractor, PipeNetwork.Endpoint destination,
                                      IItemHandler target, Item item, int amount) {
        extractor.destinationCounts().added(level, target, item, amount, destination.targetPos());
    }

    /**
     * How many of this item may still leave the source without going below "keep". Counts the whole source once per
     * transfer, every kind of item at once (each slot looked at is one inventory call). If the source has more slots
     * than maxCounted it can't be counted, so nothing is spared: the item is left alone rather than over-pulled.
     */
    private static int spareAboveKeep(Extractor extractor, IItemHandler source, int slots, Item item, int keep,
                                      int maxCounted) {
        Reference2LongOpenHashMap<Item> totals = extractor.itemTotals();
        if (!extractor.itemsCounted) {
            if (slots > maxCounted) {
                return 0;
            }
            for (int i = 0; i < slots; i++) {
                ItemStack stack = source.getStackInSlot(i);
                if (!stack.isEmpty()) {
                    totals.addTo(stack.getItem(), stack.getCount());
                }
            }
            extractor.calls += slots;
            extractor.itemsCounted = true;
        }
        return (int) Math.min(Integer.MAX_VALUE, totals.getLong(item) - keep);
    }

    /** Keeps the counted total right after items really left the source. */
    private static void takenFromSource(Extractor extractor, Item item, int amount) {
        if (extractor.itemsCounted) {
            extractor.itemTotals().addTo(item, -amount);
        }
    }

    /**
     * Nearest/farthest first: fill destinations in order (highest priority first, then by distance).
     * Destinations whose insert filter refuses the item are skipped. Returns items moved, or -1 if the source changed.
     */
    private static int sendInOrder(ServerLevel level, Extractor extractor, int sideIndex, @Nullable Scan resume,
                                   IItemHandler source, int slot, ItemStack offer,
                                   List<PipeNetwork.Endpoint> destinations, BlockPos sourcePos, boolean allowSelfFeed,
                                   boolean farthestFirst, int remaining, int fill, int maxCounted, int maxCalls) {
        // Both lists are highest priority first; they differ only in the order within one priority.
        List<PipeNetwork.Endpoint> ordered = farthestFirst ? extractor.farthestFirst() : destinations;
        int count = ordered.size();
        int moved = 0;
        int first = resume == null ? 0 : resume.destination;
        for (int step = first; step < count && remaining > 0; step++) {
            if (extractor.calls >= maxCalls) {
                if (moved == 0) {
                    extractor.itemScans[sideIndex] = Scan.at(offer, step);
                }
                break;
            }
            PipeNetwork.Endpoint destination = ordered.get(step);
            IItemHandler target = usableTarget(level, destination, sourcePos, allowSelfFeed, offer);
            if (target == null) {
                continue;
            }
            ItemStack toSend = offer;
            int room = roomFor(level, extractor, destination, target, offer, fill, maxCounted);
            if (room != NO_LIMIT) {
                if (room <= 0) {
                    continue; // already holds enough (or can't be counted)
                }
                if (room < offer.getCount()) {
                    toSend = offer.copyWithCount(room);
                }
            }
            int result = tryMove(level, extractor, sideIndex, step, resume, source, slot, toSend, target, destination,
                    maxCalls);
            if (result == SOURCE_CHANGED) {
                return moved > 0 ? moved : -1;
            }
            if (extractor.itemScans[sideIndex] != null) {
                return moved + result;
            }
            if (result == 0) {
                continue;
            }
            if (room != NO_LIMIT) {
                addedToTarget(level, extractor, destination, target, toSend.getItem(), result);
            }
            moved += result;
            remaining -= result;
            if (remaining <= 0) {
                break;
            }
            ItemStack next = source.extractItem(slot, remaining, true);
            extractor.calls++;
            if (next.isEmpty() || !ItemStack.isSameItemSameComponents(next, offer)) {
                // Empty, or (review R7) the slot shows a different item now: some inventories put "the next thing"
                // in a slot once it is emptied. The filter, Keep and Batch were checked for the first item only, so
                // the new one waits for the main loop, which checks it properly.
                break;
            }
            offer = next;
        }
        return moved;
    }

    /**
     * Round robin by splitting, one priority at a time: the highest priority destinations share the items first;
     * only what they can't take goes on to the next priority. Within one priority, the items actually in this slot
     * (up to the batch size) are divided evenly between the destinations that accept the item, starting at the
     * remembered position; any remainder goes one extra each to the first destinations in turn. When every destination
     * accepts everything this gives exactly the same result as sending one item at a time.
     * Returns items moved, or -1 if the source changed.
     */
    private static int splitRoundRobin(ServerLevel level, Extractor extractor, int sideIndex, @Nullable Scan resume, IItemHandler source,
                                       int slot, ItemStack offer, List<PipeNetwork.Endpoint> destinations,
                                       BlockPos sourcePos, boolean allowSelfFeed, int remaining, int fill,
                                       int maxCounted, int maxCalls) {
        int count = destinations.size();
        int moved = 0;
        int groupStart = 0;
        while (groupStart < count && remaining > 0 && extractor.calls < maxCalls && !offer.isEmpty()) {
            int groupEnd = PipeNetwork.priorityEnd(destinations, groupStart);
            if (resume != null && resume.destination >= groupEnd) {
                groupStart = groupEnd;
                continue;
            }
            int result = splitGroup(level, extractor, sideIndex, resume, source, slot, offer, destinations, groupStart, groupEnd,
                    sourcePos, allowSelfFeed, remaining, fill, maxCounted, maxCalls);
            if (result < 0) {
                return moved > 0 ? moved : -1;
            }
            resume = null;
            moved += result;
            remaining -= result;
            groupStart = groupEnd;
            if (extractor.itemScans[sideIndex] != null) {
                break;
            }
            if (remaining > 0 && groupStart < count) {
                // Leave room for a fresh source lookup before starting another priority.
                if (extractor.calls >= maxCalls - 1) {
                    if (moved == 0) {
                        extractor.itemScans[sideIndex] = Scan.at(offer, groupStart);
                    }
                    break;
                }
                // Whatever this priority couldn't take: see what the slot still has for the next priority.
                ItemStack next = source.extractItem(slot, remaining, true);
                extractor.calls++;
                if (!next.isEmpty() && !ItemStack.isSameItemSameComponents(next, offer)) {
                    break; // review R7: the slot shows a different item now; its rules weren't checked
                }
                offer = next;
            }
        }
        return moved;
    }

    /** Round robin within destinations [from, to) (all the same priority). Returns items moved, or -1. */
    private static int splitGroup(ServerLevel level, Extractor extractor, int sideIndex, @Nullable Scan resume, IItemHandler source,
                                  int slot, ItemStack offer, List<PipeNetwork.Endpoint> destinations, int from, int to,
                                  BlockPos sourcePos, boolean allowSelfFeed, int remaining, int fill, int maxCounted,
                                  int maxCalls) {
        int size = to - from;
        // One unit or one destination needs just the live acceptance check below.
        int eligible = size;
        if (remaining > 1 && size > 1) {
            eligible = 0;
            for (int i = from; i < to; i++) {
                PipeNetwork.Endpoint destination = destinations.get(i);
                if ((allowSelfFeed || !destination.targetPos().equals(sourcePos)) && destination.accepts(offer)) {
                    if (++eligible > remaining) {
                        break; // only the remainder matters once each share is below one
                    }
                }
            }
        }
        if (eligible == 0) {
            return 0;
        }
        int moved = 0;
        int remembered = extractor.turn(RESOURCE, sideIndex, from);
        int position = remembered >= from && remembered < to ? remembered : from;
        while (remaining > 0 && extractor.calls < maxCalls && !offer.isEmpty()) {
            int available = Math.min(offer.getCount(), remaining);
            int base = available / eligible;
            int extra = available % eligible;
            int movedThisPass = 0;
            int nextPosition = position;
            int first = resume == null ? 0 : Math.floorMod(resume.destination - position, size);
            for (int k = first; k < size; k++) {
                if (base == 0 && extra == 0) {
                    break;
                }
                int index = from + (position - from + k) % size;
                if (extractor.calls >= maxCalls) {
                    if (moved + movedThisPass == 0) {
                        extractor.itemScans[sideIndex] = Scan.at(offer, index);
                    }
                    break;
                }
                PipeNetwork.Endpoint destination = destinations.get(index);
                if ((!allowSelfFeed && destination.targetPos().equals(sourcePos)) || !destination.accepts(offer)) {
                    continue;
                }
                int share = base + (extra > 0 ? 1 : 0);
                IItemHandler target = destination.itemHandler(level);
                if (target == null) {
                    continue;
                }
                int room = roomFor(level, extractor, destination, target, offer, fill, maxCounted);
                if (room != NO_LIMIT) {
                    if (room <= 0) {
                        continue; // already holds enough (or can't be counted); its share goes to the others
                    }
                    share = Math.min(share, room);
                }
                int result = tryMove(level, extractor, sideIndex, index, resume, source, slot, offer.copyWithCount(share), target,
                        destination, maxCalls);
                if (result == SOURCE_CHANGED) {
                    extractor.rememberTurn(RESOURCE, sideIndex, from, nextPosition);
                    int delivered = moved + movedThisPass;
                    return delivered > 0 ? delivered : -1;
                }
                if (room != NO_LIMIT && result > 0) {
                    addedToTarget(level, extractor, destination, target, offer.getItem(), result);
                }
                // A refused extra is still available to the next peer at this priority.
                if (result > base) {
                    extra--;
                    nextPosition = from + (index - from + 1) % size;
                }
                movedThisPass += result;
                if (extractor.itemScans[sideIndex] != null) {
                    break;
                }
            }
            resume = null;
            position = nextPosition;
            moved += movedThisPass;
            remaining -= movedThisPass;
            if (movedThisPass == 0 || movedThisPass >= available || remaining <= 0) {
                break; // done, or nobody accepted anything more
            }
            // Someone took less than their share: spread what's left over another pass.
            ItemStack next = source.extractItem(slot, remaining, true);
            extractor.calls++;
            if (!next.isEmpty() && !ItemStack.isSameItemSameComponents(next, offer)) {
                break; // review R7: the slot shows a different item now; its rules weren't checked
            }
            offer = next;
        }
        extractor.rememberTurn(RESOURCE, sideIndex, from, position);
        return moved;
    }

    /**
     * The destination's handler, or null if it has none, would feed the source back into itself, or its insert filter
     * refuses this item.
     */
    @Nullable
    private static IItemHandler usableTarget(ServerLevel level, PipeNetwork.Endpoint destination, BlockPos sourcePos,
                                             boolean allowSelfFeed, ItemStack item) {
        if (!allowSelfFeed && destination.targetPos().equals(sourcePos)) {
            return null;
        }
        if (!destination.accepts(item)) {
            return null;
        }
        return destination.itemHandler(level);
    }

    /**
     * One safe move of up to offer.getCount() items from source slot to target. Returns items inserted, 0 if the target
     * won't take any, or SOURCE_CHANGED.
     * <p>
     * Review R1 (2026-11-09): the target is filled one slot at a time. Simulate a slot, take exactly what that slot
     * accepted out of the source, put it into that slot, then ask the next slot against what is really there now.
     * Before, every slot's simulated answer was added up first and the total extracted in one go. That promised the
     * same space twice on inventories whose slots share it (Storage Drawers shows each drawer through its own slot and
     * through an "anywhere" slot), and the surplus bounced back to the source, or was dropped at the pipe when the
     * source would not take it back (a machine's output).
     * If a slot takes less than it just promised, the rest goes through a normal insert into any slot, then back to
     * the source; never lost.
     * <p>
     * extractor.calls counts every slot asked (step 113; before, the whole simulated sweep counted as 1, so walking a big
     * storage past hundreds of full slots was invisible to the tick budget), plus 2 for each real move.
     * Step 113: destinations bigger than HINT_MIN_SLOTS are asked starting at the slot where the last stack fitted,
     * wrapping round, so every slot can still be asked before the destination counts as full.
     * Step 139: smaller destinations are still asked from slot 0 up, but within one transfer the slots it filled with
     * another item, and the slots it saw full, are skipped without asking (Endpoint slot memory); they are asked after
     * all if part of the stack finds no room elsewhere. Items land in exactly the slots they did before. Before, a
     * transfer of 13 stacks into a chest asked its first slot 13 times, its second 12 times, and so on: a Nether Star
     * pull side spent more calls per item than a diamond one and moved fewer items under the per-tick call limit.
     */
    private static int tryMove(ServerLevel level, Extractor extractor, int sideIndex, int index, @Nullable Scan resume,
                               IItemHandler source, int slot, ItemStack offer,
                               IItemHandler target, PipeNetwork.Endpoint destination, int maxCalls) {
        if (refusedBefore(extractor, target, offer)) {
            return 0; // review R6: it took none of this item a moment ago; don't walk all its slots again
        }
        int targetSlots;
        try {
            targetSlots = target.getSlots();
        } catch (RuntimeException e) {
            HandlerFailures.destination(level, destination, "items", e); // else it would end the side's run every time
            return 0;
        }
        boolean hinted = targetSlots > HINT_MIN_SLOTS;
        int start = hinted ? Math.floorMod(destination.slotHint(), targetSlots) : 0;
        if (!hinted && destination.slotMemoryId != extractor.itemTransferId) {
            // Step 139: first stack sent here in this transfer: nothing is known about the slots yet.
            destination.slotMemoryId = extractor.itemTransferId;
            destination.slotTookMask = 0L;
            destination.slotFullMask = 0L;
            if (destination.slotTookItems == null) {
                destination.slotTookItems = new ItemStack[HINT_MIN_SLOTS]; // once per destination, not per transfer
            }
        }
        // Small destinations get two rounds: the first skips the slots the memory rules out, the second (only if part
        // of the stack is still left) asks exactly those skipped slots, so every slot is asked before "full".
        int rounds = hinted ? targetSlots : targetSlots * 2;
        if (hinted && resume != null && resume.resumes(index, target, targetSlots)) {
            start = resume.nextSlot;
            rounds = resume.left;
        }
        long skipped = 0L;
        int moved = 0;
        ItemStack rest = offer;
        boolean outOfCalls = false;
        for (int asked = 0; asked < rounds && !rest.isEmpty(); asked++) {
            int s;
            long bit = 0L;
            if (hinted) {
                s = asked >= targetSlots - start ? asked - (targetSlots - start) : start + asked;
                if (extractor.calls >= maxCalls) {
                    extractor.itemScans[sideIndex] = new Scan(offer.copyWithCount(1), index,
                            new java.lang.ref.WeakReference<>(target), targetSlots, s, rounds - asked);
                    // Step 211: the storage remembers the stop too (as in step 188). A wake, a re-bind or another item
                    // drops the saved scan, and without this the next transfer would walk the same full slots again.
                    destination.rememberSlot(s);
                    outOfCalls = true;
                    break;
                }
            } else {
                boolean firstRound = asked < targetSlots;
                s = firstRound ? asked : asked - targetSlots;
                bit = 1L << s;
                if (firstRound) {
                    if ((destination.slotFullMask & bit) != 0 || ((destination.slotTookMask & bit) != 0
                            && !ItemStack.isSameItemSameComponents(destination.slotTookItems[s], rest))) {
                        skipped |= bit; // full, or holds another item this transfer put there
                        continue;
                    }
                } else if ((skipped & bit) == 0) {
                    continue; // second round: only the slots the first round skipped
                }
            }
            ItemStack after;
            try {
                after = target.insertItem(s, rest, true);
            } catch (RuntimeException e) {
                HandlerFailures.destination(level, destination, "items", e); // step 185: nothing taken out yet
                return moved;
            }
            extractor.calls++;
            if (after == null) {
                HandlerFailures.destination(level, destination, "items", new NullPointerException("insertItem gave null"));
                return moved;
            }
            int took = rest.getCount() - after.getCount();
            if (took <= 0) {
                if ((destination.slotTookMask & bit) != 0
                        && ItemStack.isSameItemSameComponents(destination.slotTookItems[s], rest)) {
                    destination.slotFullMask |= bit; // it holds this item (it took some earlier) and takes no more
                }
                continue;
            }
            if (!after.isEmpty() && !ItemStack.isSameItemSameComponents(after, rest)) {
                continue; // the slot answered with a different item; don't trust it
            }
            ItemStack extracted = source.extractItem(slot, took, false);
            extractor.calls += 2;
            if (extracted.isEmpty()) {
                return moved > 0 ? moved : SOURCE_CHANGED;
            }
            if (!ItemStack.isSameItemSameComponents(extracted, rest)) {
                // Step 195: the slot gave another item than it offered: it goes back (the filters never checked it).
                returnToSource(level, extractor, source, slot, extracted);
                return moved > 0 ? moved : SOURCE_CHANGED;
            }
            int got = extracted.getCount();
            ItemStack notTaken;
            try {
                notTaken = target.insertItem(s, extracted.copy(), false);
            } catch (RuntimeException e) {
                notTaken = null;
                HandlerFailures.destination(level, destination, "items", e);
            }
            if (notTaken == null) {
                // Step 185: the destination threw (or answered nothing): give the items back, leave it alone a while.
                extractor.calls++;
                if (!destination.held(level)) {
                    HandlerFailures.destination(level, destination, "items",
                            new NullPointerException("insertItem gave null"));
                }
                returnToSource(level, extractor, source, slot, extracted);
                return moved;
            }
            // Clamped, so a handler that answers nonsense can never make us count more than we extracted.
            int in = Math.max(0, Math.min(got, got - notTaken.getCount()));
            if (in > 0) {
                if (hinted) {
                    destination.rememberSlot(s); // the next stack starts here
                } else {
                    destination.slotTookMask |= bit; // step 139: this slot now holds this item
                    destination.slotTookItems[s] = extracted; // what really went in
                    if (!after.isEmpty() && in == took) {
                        destination.slotFullMask |= bit; // it took what it could and turned the rest away: full
                    }
                }
            }
            if (in < got) {
                // The slot took less than it said it would: try the whole target once, then give the rest back.
                ItemStack leftover = insertAnywhere(target, -1, extracted.copyWithCount(got - in),
                        e -> HandlerFailures.destination(level, destination, "items", e));
                extractor.calls++;
                if (!leftover.isEmpty()) {
                    int back = Math.min(got, leftover.getCount());
                    returnToSource(level, extractor, source, slot, leftover);
                    return moved + (got - back);
                }
            }
            destination.received(level.getGameTime());
            moved += got;
            if (got != took) {
                return moved; // the source gave something else than it offered: stop here, nothing is in doubt
            }
            rest = after;
        }
        if (!rest.isEmpty() && !outOfCalls) {
            // Every slot was asked and part of the offer is left: this destination has no more room for this item.
            noteRefused(extractor, target, offer);
        }
        return moved;
    }

    /**
     * Review R6: true if this destination already took none (or no more) of this item during this transfer. A full
     * destination is asked slot by slot only once per item per transfer, however many source slots hold that item.
     */
    private static boolean refusedBefore(Extractor extractor, IItemHandler target, ItemStack offer) {
        for (int i = 0; i < extractor.refusedSize; i++) {
            if (extractor.refusedTargets[i] == target && ItemStack.isSameItemSameComponents(extractor.refusedItems[i], offer)) {
                return true;
            }
        }
        return false;
    }

    private static void noteRefused(Extractor extractor, IItemHandler target, ItemStack offer) {
        if (extractor.refusedSize < extractor.refusedTargets.length) {
            extractor.refusedTargets[extractor.refusedSize] = target;
            extractor.refusedItems[extractor.refusedSize] = offer;
            extractor.refusedSize++;
        }
    }

    /**
     * A real insert, firstSlot first (-1: none), then every slot in turn. Returns what is left. Never throws: if a slot
     * does, failed is told, and what the slots before it took stays counted (giving that back too would double it).
     */
    private static ItemStack insertAnywhere(IItemHandler handler, int firstSlot, ItemStack stack,
                                            Consumer<RuntimeException> failed) {
        ItemStack rest = stack;
        try {
            int slots = handler.getSlots();
            boolean tryFirst = firstSlot >= 0 && firstSlot < slots;
            for (int i = tryFirst ? -1 : 0; i < slots && !rest.isEmpty(); i++) {
                if (i == firstSlot) {
                    continue;
                }
                ItemStack left = handler.insertItem(i < 0 ? firstSlot : i, rest.copy(), false);
                if (left == null) {
                    break; // answers nothing: don't trust it with more
                }
                if (left.getCount() < rest.getCount()) {
                    rest = rest.copyWithCount(left.getCount());
                }
            }
        } catch (RuntimeException e) {
            failed.accept(e);
        }
        return rest;
    }

    /** Puts items back into the source. Only if that also fails are they dropped at the pipe, never deleted. */
    private static void returnToSource(ServerLevel level, Extractor extractor, IItemHandler source, int slot,
                                       ItemStack stack) {
        ItemStack rest = insertAnywhere(source, slot, stack, e -> HandlerFailures.putBackSource(extractor, e));
        if (!rest.isEmpty()) {
            BlockPos pipePos = extractor.pos;
            BasePipeBlock.dropAt(level, pipePos, rest); // review R2: not popResource (doTileDrops)
            if (!warnedAboutDrop) {
                warnedAboutDrop = true;
                Daisychain.LOGGER.warn("An inventory near {} refused items it had accepted in simulation; "
                        + "the items were dropped at the pipe instead of being lost.", pipePos);
            }
        }
    }
}
