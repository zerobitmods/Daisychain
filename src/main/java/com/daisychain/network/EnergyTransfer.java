package com.daisychain.network;

import com.daisychain.Daisychain;
import com.daisychain.block.PipeKind;
import com.daisychain.config.UpgradeSpeeds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.energy.IEnergyStorage;

import java.util.Arrays;
import java.util.List;

/**
 * Moves energy (FE) from one pulling side to the network's destinations (step 30). The pipe never stores energy.
 * Every move is: simulate receive, real extract of what the destination accepted, real receive of exactly what was
 * extracted. Anything a destination refuses after promising to take it goes back to the source, then to the other
 * destinations. Energy is never created here.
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

    private static boolean warnedAboutLeftover;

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
        IEnergyStorage source = extractor.energySource(level, side);
        if (source == null) {
            return 0;
        }
        setUpRoutes(level, extractor);
        int limit = sideBatch > 0 ? Math.min(sideBatch, tierAmount) : tierAmount;
        if (keep > 0) {
            int stored = source.getEnergyStored();
            extractor.calls++;
            long spare = (long) stored - keep;
            if (spare <= 0) {
                extractor.sawItems = stored > 0; // has energy, all of it kept: back off like a blocked side
                return 0;
            }
            limit = (int) Math.min(limit, spare);
        }
        int offer = Math.min(limit, source.extractEnergy(limit, true)); // step F118 (195): never past the limit
        extractor.calls++;
        if (offer <= 0) {
            return 0; // empty, or the block doesn't let energy out
        }
        extractor.sawItems = true; // the source has something to give
        BlockPos sourcePos = extractor.pos.relative(side);
        return splitEvenly(level, extractor, sideIndex, source, offer, destinations, sourcePos, allowSelfFeed, fill,
                maxCalls);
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
     * that pushed it. amount is already capped by the side's speed. Returns the FE taken (simulate: the FE that would
     * be taken). No allocation.
     */
    static int push(ServerLevel level, Extractor extractor, Direction side, List<PipeNetwork.Endpoint> destinations,
                    boolean allowSelfFeed, int amount, int fill, int maxCalls, boolean simulate) {
        extractor.calls = 0;
        if (destinations.isEmpty() || amount <= 0) {
            return 0;
        }
        setUpRoutes(level, extractor);
        BlockPos sourcePos = extractor.pos.relative(side);
        if (simulate) {
            return simulatePush(level, extractor, side.get3DDataValue(), amount, destinations, sourcePos, allowSelfFeed, fill, maxCalls);
        }
        PushSource source = extractor.pushSource;
        source.offer(amount);
        try {
            splitEvenly(level, extractor, side.get3DDataValue(), source, amount, destinations, sourcePos,
                    allowSelfFeed, fill, maxCalls);
        } catch (RuntimeException e) {
            HandlerFailures.side(extractor, side, e);
        }
        // Also after a throw: what the destinations already got must be paid for by the pushing block, or it is
        // doubled.
        int taken = source.taken;
        source.offer(0);
        return taken;
    }

    /** Step 109: how much a push of amount FE would be taken, asking each destination in simulation only. */
    private static int simulatePush(ServerLevel level, Extractor extractor, int sideIndex, int amount,
                                    List<PipeNetwork.Endpoint> destinations, BlockPos sourcePos, boolean allowSelfFeed,
                                    int fill, int maxCalls) {
        int remaining = amount;
        int total = 0;
        for (int i = 0; i < destinations.size() && remaining > 0 && extractor.calls < maxCalls; i++) {
            PipeNetwork.Endpoint destination = destinations.get(i);
            if ((!allowSelfFeed && destination.targetPos().equals(sourcePos)) || !destination.acceptsEnergy()) {
                continue;
            }
            IEnergyStorage target = destination.energyHandler(level);
            if (target == null) {
                continue;
            }
            int want = Math.min(remaining, extractor.routeCap(sideIndex, destination));
            if (want <= 0) {
                continue;
            }
            long room = roomFor(level, extractor, destination, target, fill);
            if (room != NO_LIMIT) {
                if (room <= 0) {
                    continue;
                }
                want = (int) Math.min(want, room);
            }
            int accepted;
            try {
                accepted = Math.min(want, target.receiveEnergy(want, true));
            } catch (RuntimeException e) {
                HandlerFailures.destination(level, destination, "energy", e);
                continue; // the pushing block still hears what the others would take
            }
            extractor.calls++;
            if (accepted > 0) {
                total += accepted;
                remaining -= accepted;
            }
        }
        return total;
    }

    /**
     * Step 109: stands in for the block that pushes energy, so a push runs through the same safe move code as a pull.
     * "Extracting" takes from the pushed amount; "receiving" (energy a destination took back out of a promise) hands
     * it back. taken = FE that left the pushing block.
     */
    static final class PushSource implements IEnergyStorage {
        private int available;
        private int taken;

        void offer(int amount) {
            available = Math.max(0, amount);
            taken = 0;
        }

        @Override
        public int receiveEnergy(int maxReceive, boolean simulate) {
            int n = Math.max(0, Math.min(maxReceive, taken));
            if (!simulate) {
                taken -= n;
                available += n;
            }
            return n;
        }

        @Override
        public int extractEnergy(int maxExtract, boolean simulate) {
            int n = Math.max(0, Math.min(maxExtract, available));
            if (!simulate) {
                available -= n;
                taken += n;
            }
            return n;
        }

        @Override
        public int getEnergyStored() {
            return available;
        }

        @Override
        public int getMaxEnergyStored() {
            return available + taken;
        }

        @Override
        public boolean canExtract() {
            return true;
        }

        @Override
        public boolean canReceive() {
            return false;
        }
    }

    /**
     * FE the destination may still receive: the lower of the pull side's Fill destination to (fill, 0 = off) and the
     * destination's own Max stock (0 = off), minus what it holds. NO_LIMIT if neither is set; 0 or less when full.
     */
    private static long roomFor(ServerLevel level, Extractor extractor, PipeNetwork.Endpoint destination,
                                IEnergyStorage target, int fill) {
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
            return (long) limit - target.getEnergyStored();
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
    private static int splitEvenly(ServerLevel level, Extractor extractor, int sideIndex, IEnergyStorage source,
                                       int offer, List<PipeNetwork.Endpoint> destinations, BlockPos sourcePos,
                                       boolean allowSelfFeed, int fill, int maxCalls) {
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
                    IEnergyStorage target = destination.energyHandler(level);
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
                    int result = tryMove(level, extractor, source, share, target, destination, destinations);
                    if (result < 0) {
                        sourceEmpty = true;
                        break;
                    }
                    if (result > 0) destination.received(level.getGameTime());
                    extractor.addRouteSent(sideIndex, destination, result);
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
     */
    private static int tryMove(ServerLevel level, Extractor extractor, IEnergyStorage source, int want,
                               IEnergyStorage target, PipeNetwork.Endpoint destination,
                               List<PipeNetwork.Endpoint> others) {
        int accepted;
        try {
            accepted = target.receiveEnergy(want, true);
        } catch (RuntimeException e) {
            HandlerFailures.destination(level, destination, "energy", e); // step F109
            return 0;
        }
        extractor.calls++;
        if (accepted <= 0) {
            return 0;
        }
        int extracted = source.extractEnergy(Math.min(accepted, want), false);
        extractor.calls++;
        if (extracted <= 0) {
            return -1;
        }
        int received;
        try {
            received = target.receiveEnergy(extracted, false);
        } catch (RuntimeException e) {
            // Step F109: give the energy back; the destination is left alone for a while.
            extractor.calls++;
            HandlerFailures.destination(level, destination, "energy", e);
            putBack(level, extractor, source, extracted, target, others);
            return 0;
        }
        extractor.calls++;
        if (received >= extracted) {
            return extracted;
        }
        // The destination took less than it promised: put the rest back where it came from (or somewhere else).
        int kept = Math.max(0, received);
        putBack(level, extractor, source, extracted - kept, target, others);
        return kept;
    }

    /**
     * Returns energy that was extracted but not accepted: first into the source, then into any other destination.
     * Only a source and every destination refusing energy they just offered or promised could leave some over; that
     * is logged once (energy can't be dropped).
     */
    private static void putBack(ServerLevel level, Extractor extractor, IEnergyStorage source, int rest,
                                IEnergyStorage failed, List<PipeNetwork.Endpoint> others) {
        // Step F136: each call is guarded, so a storage that throws here can't stop the rest going to the next one.
        try {
            extractor.calls++;
            rest -= Math.max(0, Math.min(rest, source.receiveEnergy(rest, false)));
        } catch (RuntimeException e) {
            HandlerFailures.putBackSource(extractor, e);
        }
        // Step F110 (port of 190): first into destinations that take energy; only if some is still left, into the ones
        // switched off for energy rather than lose it.
        for (int pass = 0; pass < 2 && rest > 0; pass++) {
            for (int i = 0; i < others.size() && rest > 0; i++) {
                PipeNetwork.Endpoint endpoint = others.get(i);
                if (endpoint.acceptsEnergy() != (pass == 0)) {
                    continue;
                }
                IEnergyStorage other = endpoint.energyHandler(level);
                if (other != null && other != failed && other != source) {
                    try {
                        extractor.calls++;
                        rest -= Math.max(0, Math.min(rest, other.receiveEnergy(rest, false)));
                    } catch (RuntimeException e) {
                        HandlerFailures.destination(level, endpoint, "energy", e);
                    }
                }
            }
        }
        if (rest > 0 && !warnedAboutLeftover) {
            warnedAboutLeftover = true;
            Daisychain.LOGGER.warn("Energy storages near {} refused {} FE they had offered or accepted in simulation; "
                    + "nothing would take it back.", extractor.pos, rest);
        }
    }
}
