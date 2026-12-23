package com.daisychain.network;

import com.daisychain.block.Distribution;
import com.daisychain.block.PipeKind;
import com.daisychain.filter.ItemFilter;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import javax.annotation.Nullable;
import java.util.List;

/**
 * Moves items from one pulling side to the network's destinations.
 * 26.1 port (step P8): on NeoForge 26.1's ResourceHandler directly. Every move is one transaction: insert into a
 * destination slot, take exactly that many of the same item out of the source, commit only if both match; anything
 * else is rolled back, so nothing is ever "in hand". (1.21.1: simulate, real extract, real insert, and a put-back if
 * the destination took less than it promised.) Items are never created or deleted here.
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
        ResourceHandler<ItemResource> source = extractor.source(level, side);
        if (source == null) {
            return 0;
        }
        BlockPos sourcePos = extractor.pos.relative(side);
        MoveBatch batch = MoveBatch.MOVES;
        if (batch.pure) {
            // A group can stay open only while every handler is trusted.
            TrustCache trust = extractor.sourceTrust(side);
            if (trust.trusted(level, sourcePos, source)) {
                batch.sourceTrust = trust;
            } else {
                batch.leavePure(); // before the source is asked anything
            }
        }
        int slots = source.size();
        if (slots <= 0) {
            return 0;
        }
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
            ItemStack offer = offerFrom(source, slot, overrides ? tierLeft : Math.min(tierLeft, sideLeft));
            extractor.calls++;
            if (offer.isEmpty() || (filter != null && !filter.test(offer, deny))) {
                scanned++;
                continue;
            }
            if (nobodyTakes != null && ItemStack.isSameItemSameComponents(nobodyTakes, offer)) {
                noteGives(extractor, source, slot);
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
                noteGives(extractor, source, slot);
                scanned++; // this item's batch is used up for this transfer
                continue;
            }
            if (itemKeep > 0) {
                // Only the items above the "keep" amount may leave.
                int spare = spareAboveKeep(extractor, source, slots, offer.getItem(), itemKeep, maxCounted);
                if (spare <= 0) {
                    noteGives(extractor, source, slot);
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
            if (MoveBatch.MOVES.groupAborted) {
                extractor.sawItems = true; // the source has items (they went back to it): no backing off as if empty
                moved = 0; // step P61: the shared root was rolled back, so nothing from this group actually moved
                break;
            }
            if (movedFromSlot > 0) {
                extractor.sawItems = true; // the source gives (step P10: known from the move itself)
            } else {
                noteGives(extractor, source, slot);
            }
            if (movedFromSlot < 0) {
                scanned++; // the source changed under us, or this slot gives nothing; move on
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
    private static int roomBelowFill(Extractor extractor, ResourceHandler<ItemResource> target, Item item, int fill,
                                     int maxCounted, BlockPos place) {
        extractor.fillChecked = true;
        StockCounts counts = extractor.destinationCounts();
        int cached = counts.find(target, item);
        if (cached >= 0) {
            return (int) Math.max(0L, fill - counts.total(cached));
        }
        int slots = target.size();
        if (slots > maxCounted) {
            extractor.fillSkipped = true;
            return CANT_COUNT;
        }
        long total = countOf(target, slots, item);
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
                               ResourceHandler<ItemResource> target, ItemStack offer, int fill, int maxCounted) {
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
                                      ResourceHandler<ItemResource> target, Item item, int amount) {
        extractor.destinationCounts().added(level, target, item, amount, destination.targetPos());
    }

    /**
     * How many of this item may still leave the source without going below "keep". Counts the whole source once per
     * transfer, every kind of item at once (each slot looked at is one inventory call). If the source has more slots
     * than maxCounted it can't be counted, so nothing is spared: the item is left alone rather than over-pulled.
     */
    private static int spareAboveKeep(Extractor extractor, ResourceHandler<ItemResource> source, int slots, Item item,
                                      int keep, int maxCounted) {
        Reference2LongOpenHashMap<Item> totals = extractor.itemTotals();
        if (!extractor.itemsCounted) {
            if (slots > maxCounted) {
                return 0;
            }
            for (int i = 0; i < slots; i++) {
                ItemResource resource = source.getResource(i);
                if (!resource.isEmpty()) {
                    Item kind = resource.getItem();
                    totals.put(kind, StockCounts.addAmount(totals.getLong(kind), source.getAmountAsLong(i)));
                }
            }
            extractor.calls += slots;
            extractor.itemsCounted = true;
        }
        return (int) Math.min(Integer.MAX_VALUE, totals.getLong(item) - keep);
    }

    /** How many of this item (any data) the handler holds: one look per slot, counted by the callers. */
    private static long countOf(ResourceHandler<ItemResource> handler, int slots, Item item) {
        long total = 0;
        for (int i = 0; i < slots; i++) {
            if (handler.getResource(i).is(item)) {
                total = StockCounts.addAmount(total, handler.getAmountAsLong(i));
            }
        }
        return total;
    }

    /**
     * What the slot shows: up to amount (at most one stack, as before) of the item in it. Empty if the slot is empty.
     * One inventory call.
     * <p>
     * 26.1 (step P10): a look, not a take. P8 asked with a take that was rolled back (1.21.1's simulated extract), which
     * cost one more transaction per move. A source that gives less than it shows is handled by the move itself
     * (tryMove retries with what it really gave); one that gives nothing moves on to the next slot, as before.
     */
    private static ItemStack offerFrom(ResourceHandler<ItemResource> source, int slot, int amount) {
        if (amount <= 0) {
            return ItemStack.EMPTY;
        }
        ItemResource resource = source.getResource(slot);
        if (resource.isEmpty()) {
            return ItemStack.EMPTY;
        }
        int shown = Math.min(Math.min(amount, resource.getMaxStackSize()), source.getAmountAsInt(slot));
        return shown > 0 ? resource.toStack(shown) : ItemStack.EMPTY;
    }

    /**
     * Step P10: sets extractor.sawItems if this slot (which showed an item the filter lets through, and moved nothing)
     * really gives some. Asked only until one does, so a side whose destinations are full asks once per transfer.
     */
    private static void noteGives(Extractor extractor, ResourceHandler<ItemResource> source, int slot) {
        if (!extractor.sawItems) {
            extractor.sawItems = gives(source, slot);
            extractor.calls++;
        }
    }

    /**
     * 26.1 (step P10): whether the slot really gives any of its item, asked with a take that is rolled back. Only used
     * when nothing moved, to tell "the destinations are full" (waiting) from "nothing here will come out" (nothing to
     * pull), as 1.21.1's simulated extract did. One inventory call.
     */
    private static boolean gives(ResourceHandler<ItemResource> source, int slot) {
        ItemResource resource = source.getResource(slot);
        if (resource.isEmpty()) {
            return false;
        }
        Transaction trial = MoveBatch.MOVES.trial();
        boolean gives;
        try {
            gives = source.extract(slot, resource, 1, trial) > 0;
        } finally {
            MoveBatch.MOVES.closeTrial(trial); // step P55: also closes what the source left open
        }
        return gives && !MoveBatch.MOVES.sourceLeaked; // step P58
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
                                   ResourceHandler<ItemResource> source, int slot,
                                   ItemStack offer,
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
            ResourceHandler<ItemResource> target = usableTarget(level, destination, source, sourcePos, allowSelfFeed,
                    offer);
            if (MoveBatch.MOVES.groupAborted) {
                return -1; // leaving the shared group rolled it back; stop before doing an ungrouped move
            }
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
            int result = tryMove(level, extractor, sideIndex, step, resume, source, slot, toSend, target, destination, maxCalls);
            if (result == SOURCE_CHANGED || MoveBatch.MOVES.groupAborted) {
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
            ItemStack next = offerFrom(source, slot, remaining);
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
    private static int splitRoundRobin(ServerLevel level, Extractor extractor, int sideIndex, @Nullable Scan resume,
                                       ResourceHandler<ItemResource> source,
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
            if (result < 0 || MoveBatch.MOVES.groupAborted) {
                return moved > 0 ? moved : -1; // step P61: a rolled-back shared root ends the transfer here too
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
                ItemStack next = offerFrom(source, slot, remaining);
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
    private static int splitGroup(ServerLevel level, Extractor extractor, int sideIndex, @Nullable Scan resume,
                                  ResourceHandler<ItemResource> source,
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
                ResourceHandler<ItemResource> target = trustChecked(level, destination, source,
                        destination.itemHandler(level));
                if (MoveBatch.MOVES.groupAborted) {
                    extractor.rememberTurn(RESOURCE, sideIndex, from, nextPosition);
                    return -1; // leaving the shared group rolled it back; stop before doing an ungrouped move
                }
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
                if (result == SOURCE_CHANGED || MoveBatch.MOVES.groupAborted) {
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
            ItemStack next = offerFrom(source, slot, remaining);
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
    private static ResourceHandler<ItemResource> usableTarget(ServerLevel level, PipeNetwork.Endpoint destination,
                                                              ResourceHandler<ItemResource> source, BlockPos sourcePos,
                                                              boolean allowSelfFeed, ItemStack item) {
        if (!allowSelfFeed && destination.targetPos().equals(sourcePos)) {
            return null;
        }
        if (!destination.accepts(item)) {
            return null;
        }
        return trustChecked(level, destination, source, destination.itemHandler(level));
    }

    /**
     * Step P61: target, after leaving the shared group root if the move from source to it can't run there: target isn't
     * trusted, or it is the source itself (a move inside one container can change the slot it takes
     * from). Before anything else asks target, so no other mod's handler runs inside the group.
     */
    @Nullable
    private static ResourceHandler<ItemResource> trustChecked(ServerLevel level, PipeNetwork.Endpoint destination,
                                                              ResourceHandler<ItemResource> source,
                                                              @Nullable ResourceHandler<ItemResource> target) {
        MoveBatch batch = MoveBatch.MOVES;
        if (target != null && batch.pure && (target == source || !destination.itemTrusted(level, target))) {
            batch.leavePure();
        }
        return target;
    }

    /**
     * One safe move of up to offer.getCount() items from source slot to target. Returns items inserted, 0 if the target
     * won't take any, or SOURCE_CHANGED.
     * <p>
     * Review R1 (2026-11-09): the target is filled one slot at a time, each slot against what is really there now, so
     * inventories whose slots share space (Storage Drawers shows each drawer through its own slot and through an
     * "anywhere" slot) are never promised the same space twice.
     * <p>
     * 26.1 port (step P8): each slot is one transaction: insert into the slot, take exactly that many of the same item
     * out of the source, commit only if the two match. Anything else rolls back (nothing moved), so there is no put-back
     * and nothing to drop. A 26.1 source is told which item to give, so it can't hand over another one (step 195). A
     * destination that throws while inserting is rolled back and left alone a while (step 185). One whose commit
     * callback throws has already taken the items (NeoForge applies every change of a committed transaction first and
     * runs every callback; the exception comes after): counted as moved, the destination is left alone a while.
     * Step P10: the slot's transaction is part of the transfer's batch (MoveBatch): it can still be rolled back on its
     * own, and becomes final with the others when the transfer ends. The offer is what the source slot shows; if the
     * source gives less, the slot is asked once more for exactly that.
     * <p>
     * extractor.calls counts every handler call: each slot asked (step 113) and each take from the source (1.21.1
     * counted 3 per real move: simulated insert, real extract, real insert; now 2).
     * Step 113: destinations bigger than HINT_MIN_SLOTS are asked starting at the slot where the last stack fitted,
     * wrapping round, so every slot can still be asked before the destination counts as full.
     * Step 139: smaller destinations are still asked from slot 0 up, but within one transfer the slots it filled with
     * another item, and the slots it saw full, are skipped without asking (Endpoint slot memory); they are asked after
     * all if part of the stack finds no room elsewhere. Items land in exactly the slots they did before.
     */
    private static int tryMove(ServerLevel level, Extractor extractor, int sideIndex, int index, @Nullable Scan resume,
                               ResourceHandler<ItemResource> source, int slot,
                               ItemStack offer, ResourceHandler<ItemResource> target, PipeNetwork.Endpoint destination,
                               int maxCalls) {
        if (refusedBefore(extractor, target, offer)) {
            return 0; // review R6: it took none of this item a moment ago; don't walk all its slots again
        }
        int targetSlots;
        try {
            targetSlots = target.size();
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
        ItemResource resource = ItemResource.of(offer);
        // Small destinations get two rounds: the first skips the slots the memory rules out, the second (only if part
        // of the stack is still left) asks exactly those skipped slots, so every slot is asked before "full".
        int rounds = hinted ? targetSlots : targetSlots * 2;
        if (hinted && resume != null && resume.resumes(index, target, targetSlots)) {
            start = resume.nextSlot;
            rounds = resume.left;
        }
        long skipped = 0L;
        int moved = 0;
        int left = offer.getCount();
        boolean outOfCalls = false;
        boolean retried = false;
        for (int asked = 0; asked < rounds && left > 0; asked++) {
            if (MoveBatch.MOVES.groupAborted) {
                break; // step P61: the shared root was rolled back (by the retry below's failed move): no more moves
            }
            int s;
            long bit = 0L;
            if (hinted) {
                s = asked >= targetSlots - start ? asked - (targetSlots - start) : start + asked;
                if (extractor.calls >= maxCalls) {
                    // Step 188: a destination with thousands of slots stops at the call limit like everything else;
                    // the next transfer starts at this slot, so the slots past it are still reached. Step P66: kept
                    // next to the side's own resume point (P65), which a wake or a different first item drops.
                    destination.rememberSlot(s);
                    extractor.itemScans[sideIndex] = new Scan(offer.copyWithCount(1), index,
                            new java.lang.ref.WeakReference<>(target), targetSlots, s, rounds - asked);
                    outOfCalls = true;
                    break;
                }
            } else {
                boolean firstRound = asked < targetSlots;
                s = firstRound ? asked : asked - targetSlots;
                bit = 1L << s;
                if (firstRound) {
                    if ((destination.slotFullMask & bit) != 0 || ((destination.slotTookMask & bit) != 0
                            && !ItemStack.isSameItemSameComponents(destination.slotTookItems[s], offer))) {
                        skipped |= bit; // full, or holds another item this transfer put there
                        continue;
                    }
                } else if ((skipped & bit) == 0) {
                    continue; // second round: only the slots the first round skipped
                }
            }
            int in;
            boolean commitThrew;
            MoveBatch batch = MoveBatch.MOVES;
            // Step P61: the source and this target were checked when they were first asked (transfer, trustChecked).
            boolean pair = batch.pure;
            TransactionContext move = batch.begin(pair);
            boolean kept = false;
            boolean dirty = true; // step P59: until the destination is seen to take none
            try {
                try {
                    in = target.insert(s, resource, left, move);
                    if (pair && in > 0 && MoveBatch.failInto != null && destination.targetPos().equals(MoveBatch.failInto)) {
                        // Step P61, tests only: a plain container throws after taking items, later in a group.
                        if (MoveBatch.failSkip > 0) {
                            MoveBatch.failSkip--;
                        } else if (batch.groupMoves > 0) {
                            MoveBatch.failInto = null;
                            throw new IllegalStateException("test: a plain container threw after taking items");
                        }
                    }
                } catch (RuntimeException e) {
                    HandlerFailures.destination(level, destination, "items", e); // step 185: rolled back
                    return moved;
                }
                if (batch.destinationLeftOpen()) {
                    // Step P56: it left a transaction of its own open: rolled back, left alone (step P58: an hour).
                    HandlerFailures.destinationLeaked(level, destination, "items");
                    return moved;
                }
                if (in > left) {
                    // Step P55: says it took more than it was offered: rolled back, left alone a while.
                    HandlerFailures.destination(level, destination, "items", HandlerFailures.tookMore(in, left));
                    return moved;
                }
                extractor.calls++;
                if (in <= 0) {
                    dirty = false;
                    if ((destination.slotTookMask & bit) != 0
                            && ItemStack.isSameItemSameComponents(destination.slotTookItems[s], offer)) {
                        destination.slotFullMask |= bit; // it holds this item (it took some earlier) and takes no more
                    }
                    continue; // rolled back (nothing changed)
                }
                int out = source.extract(slot, resource, in, move);
                extractor.calls++;
                if (batch.sourceLeftOpen()) {
                    throw HandlerFailures.sourceLeftOpen(); // step P55 (move by move): rolled back, the side's run ends
                }
                if (out != in) {
                    // Rolled back. Step P10: the offer is what the slot shows, so a source may give less than that
                    // (some storages hold part back): ask this slot again for exactly what it gave, once.
                    if (out > 0 && out < in && !retried) {
                        retried = true;
                        left = out;
                        asked--;
                        continue;
                    }
                    // Gives nothing (or not what it just said): nothing moved, the caller moves on.
                    return moved > 0 ? moved : SOURCE_CHANGED;
                }
                destination.received(level.getGameTime(), move);
                commitThrew = batch.keep();
                kept = true;
                if (batch.leaked) {
                    // Step P55: a handler (source or destination) left a transaction open, so this move was rolled
                    // back. The side now goes move by move for a while, which names the block.
                    return moved;
                }
                if (commitThrew) {
                    // The change is already applied: the items are in the destination. Leave it alone a while.
                    HandlerFailures.destination(level, destination, "items", batch.commitError);
                }
            } finally {
                if (!kept) {
                    if (dirty) {
                        if (pair) {
                            destination.revokeItemTrust(); // step P61: it did what a plain container can't
                        }
                        batch.abortMove();
                    } else {
                        batch.drop();
                    }
                }
            }
            if (hinted) {
                destination.rememberSlot(s); // the next stack starts here
            } else {
                destination.slotTookMask |= bit; // step 139: this slot now holds this item
                destination.slotTookItems[s] = offer; // what really went in (offer is never changed)
                if (in < left) {
                    destination.slotFullMask |= bit; // it took what it could and turned the rest away: full
                }
            }
            moved += in;
            batch.keptMoved += in;
            left -= in;
            if (commitThrew) {
                return moved;
            }
        }
        if (left > 0 && !outOfCalls) {
            // Every slot was asked and part of the offer is left: this destination has no more room for this item.
            noteRefused(extractor, target, offer);
        }
        return moved;
    }

    /**
     * Review R6: true if this destination already took none (or no more) of this item during this transfer. A full
     * destination is asked slot by slot only once per item per transfer, however many source slots hold that item.
     */
    private static boolean refusedBefore(Extractor extractor, ResourceHandler<ItemResource> target, ItemStack offer) {
        for (int i = 0; i < extractor.refusedSize; i++) {
            if (extractor.refusedTargets[i] == target && ItemStack.isSameItemSameComponents(extractor.refusedItems[i], offer)) {
                return true;
            }
        }
        return false;
    }

    private static void noteRefused(Extractor extractor, ResourceHandler<ItemResource> target, ItemStack offer) {
        if (extractor.refusedSize < extractor.refusedTargets.length) {
            extractor.refusedTargets[extractor.refusedSize] = target;
            extractor.refusedItems[extractor.refusedSize] = offer;
            extractor.refusedSize++;
        }
    }
}
