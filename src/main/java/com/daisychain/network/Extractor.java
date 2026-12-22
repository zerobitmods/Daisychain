package com.daisychain.network;

import com.daisychain.block.ChannelFace;
import com.daisychain.compat.Chemicals;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.filter.ItemFilter;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.items.IItemHandler;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Arrays;

/** Runtime state for one pipe that has at least one pulling side. Not saved. */
final class Extractor {
    final BlockPos pos;
    /** What the pipe carries; decides which transfer runs and which speeds apply. */
    PipeKind kind = PipeKind.ITEM;
    int extractMask;
    /** Index in NetworkManager's list, for O(1) removal. */
    int index = -1;
    /** Earliest tick any side is due (the minimum of sideNextRun). Long.MAX_VALUE = asleep until redstone changes. */
    long nextRun;
    /**
     * Each pull side keeps its own schedule, because each side can have a different upgrade (speed).
     * Indexed by Direction.get3DDataValue(). 0 = run as soon as possible, Long.MAX_VALUE = asleep.
     */
    final long[] sideNextRun = new long[6];
    final int[] sideBackoff = {1, 1, 1, 1, 1, 1};
    final long[] sideLastRun = {Long.MIN_VALUE / 2, Long.MIN_VALUE / 2, Long.MIN_VALUE / 2,
            Long.MIN_VALUE / 2, Long.MIN_VALUE / 2, Long.MIN_VALUE / 2};
    /** Set during a transfer when the source had items to offer (used to tell "empty" from "destinations full"). */
    boolean sawItems;
    /** The pipe's settings. Same lifetime as this extractor (it unregisters when removed). */
    @Nullable
    PipeDataBlockEntity data;
    boolean poweredKnown;
    boolean lastPowered;
    /** One bit per side: the redstone signal turned on since that side last ran (for pulse mode). */
    int pendingPulse;
    /**
     * One bit per pull side asleep because the block next to it offers nothing to pull (step 34): no work at all until
     * a neighbor changes (BasePipeBlock.neighborChanged) or a neighbor's capability changes (the caches' listener).
     */
    int idleMask;
    /** Universal pipes track attempts, single-resource pipes track successful sends (index = resource * 6 + side). */
    final long[] resourceLastRun = new long[PipeKind.RESOURCE_COUNT * 6];
    /** Round robin position per side per resource (index = resource * 6 + side). */
    final int[] roundRobin = new int[PipeKind.RESOURCE_COUNT * 6];
    // Overflow groups have independent turns. Keep the one-priority path allocation-free.
    private final Int2IntOpenHashMap[] overflowTurns = new Int2IntOpenHashMap[PipeKind.RESOURCE_COUNT];

    // select() brackets both scheduled pulls and externally pushed energy. Channel 1 keeps the
    // ordinary cursor, so adding channels never changes its turn or allocates for plain faces.
    private int selectedChannel;

    private int overflowKey(int side, int from) {
        return (from * 6 + side) * ChannelFace.LIMIT + selectedChannel;
    }

    int turn(int resource, int side, int from) {
        if (from == 0) {
            return selectedChannel == 0 ? roundRobin[resource * 6 + side]
                    : schedule(side).turns[resource * ChannelFace.LIMIT + selectedChannel];
        }
        var turns = overflowTurns[resource];
        return turns == null ? from : turns.getOrDefault(overflowKey(side, from), from);
    }

    void rememberTurn(int resource, int side, int from, int next) {
        if (from == 0) {
            if (selectedChannel == 0) roundRobin[resource * 6 + side] = next;
            else schedule(side).turns[resource * ChannelFace.LIMIT + selectedChannel] = next;
        } else {
            if (overflowTurns[resource] == null) {
                if (next == from) {
                    return;
                }
                overflowTurns[resource] = new Int2IntOpenHashMap(2);
            }
            overflowTurns[resource].put(overflowKey(side, from), next);
        }
    }
    /** Step 108: SideStatus per side per resource (index = resource * 6 + side), from the side's last run. */
    final byte[] sideStatus = new byte[PipeKind.RESOURCE_COUNT * 6];
    /**
     * Step F121 (198): game time each side started waiting (something to send, nowhere it fits, or no destinations at
     * all); 0 while it moves or has nothing to send. Read by /daisychain stuck; written where the status is.
     */
    final long[] stuckSince = new long[6];
    /**
     * Step F123 (200): what each side moved per resource (items, mB, FE) in the current and the last full window of
     * MOVED_WINDOW ticks, for Jade's "Last 10 s" line. Rolled where the side runs; no allocation.
     */
    final long[] movedWindow = new long[PipeKind.RESOURCE_COUNT * 6];
    final long[] movedLastWindow = new long[PipeKind.RESOURCE_COUNT * 6];
    long movedWindowStart = Long.MIN_VALUE; // not started yet
    /** Calls into other blocks' inventories made by the current/last transfer (counts toward the tick budget). */
    int calls;
    /**
     * Side to try first next time. When the tick budget runs out partway through this pipe, the sides that
     * didn't get a turn go first next tick, so one busy side can't starve the others.
     */
    int sideCursor;
    /** Keep in source, items: how many of each item the source holds, counted in one go when first needed. */
    @Nullable
    private Reference2LongOpenHashMap<Item> itemTotals;
    /** itemTotals is filled for the current transfer. */
    boolean itemsCounted;

    Reference2LongOpenHashMap<Item> itemTotals() {
        if (itemTotals == null) {
            itemTotals = new Reference2LongOpenHashMap<>();
        }
        return itemTotals;
    }

    // Resource passes on a side run sequentially. Reuse the same bounded counting caches for
    // fluids and chemicals, and for destinations. Plain transfers never need to allocate either one.
    private StockCounts sourceCounts;
    private StockCounts destinationCounts;

    StockCounts sourceCounts() {
        if (sourceCounts == null) {
            sourceCounts = new StockCounts();
        }
        return sourceCounts;
    }

    StockCounts destinationCounts() {
        if (destinationCounts == null) {
            destinationCounts = new StockCounts();
        }
        return destinationCounts;
    }

    void clearTransferCaches() {
        while (refusedSize > 0) {
            refusedSize--;
            refusedTargets[refusedSize] = null;
            refusedItems[refusedSize] = null;
        }
        itemsCounted = false;
        if (itemTotals != null) {
            itemTotals.clear(); // also when the source threw halfway through the count
        }
        if (sourceCounts != null) {
            sourceCounts.clear();
        }
        if (destinationCounts != null) {
            destinationCounts.clear();
        }
    }

    /** One bit per side: Keep in source is on but the source has too many slots to count, so that side is paused. */
    int keepPausedMask;

    /**
     * Bit for one resource of one side in keepPausedMask / fillPausedMask, and index base for roundRobin: each resource
     * of a side has its own (step 31), so a universal pipe's items don't overwrite its fluids' notices.
     */
    static int statusBit(int resource, int side) {
        return 1 << (resource * 6 + side);
    }
    /** This transfer met a destination too big to count for "fill destination to" (it was skipped). */
    boolean fillSkipped;
    /** This transfer checked at least one destination for "fill destination to". */
    boolean fillChecked;
    /** One bit per side: Fill destination to skipped a destination last time because it was too big to count. */
    int fillPausedMask;
    /** Step 172: mB the current chemical transfer has really moved (kept right if a throw ends it half way). */
    long chemicalMoved;
    /** Items moved this transfer per filter entry that has its own Batch (reused; cleared at each such transfer). */
    int[] entryMoved;

    void resetEntryCounts() {
        if (entryMoved == null) {
            entryMoved = new int[ItemFilter.SIZE];
        } else {
            Arrays.fill(entryMoved, 0);
        }
    }
    /**
     * Step F102: what the upgrade's amount and the side's Batch still allow in the current chemical transfer, shared by
     * its four type passes (ChemicalTransfer).
     */
    long chemicalTierLeft;
    long chemicalSideLeft;

    /**
     * The pipe's block state as of its last run (step 36), or null to read it again. Cleared whenever the pipe's
     * state changes (NetworkManager.onPipeChanged, called from BasePipeBlock.onPlace) or the extractor is set up.
     */
    @Nullable
    BlockState cachedState;
    /**
     * Review R6 (2026-11-09): destinations that have no room for an item during the current transfer (each one's slots
     * were all asked once), so the other source slots holding that item don't make the pipe walk them again. Reused
     * every transfer; refusedSize = 0 empties it, and the references are cleared after each transfer. (The step 36
     * scratch arrays that used to be here went with review R1: items are now committed one destination slot at a time.)
     */
    final IItemHandler[] refusedTargets = new IItemHandler[8];
    final ItemStack[] refusedItems = new ItemStack[8];
    int refusedSize;
    /**
     * Step F65 (port of 139): a number for the current item transfer, new every transfer (ItemTransfer.transfer). What a
     * destination's Endpoint slot memory says only counts while its Endpoint.slotMemoryId equals this, so it never
     * outlives the transfer that learned it.
     */
    int itemTransferId;

    /** Destinations sorted nearest first, for the network they were computed from. */
    @Nullable
    PipeNetwork sortedFor;
    /**
     * Step 117 (review R13): a destination's priority changed in place, so the same network must be sorted again on
     * the next run (within the re-sort budget, like after a rebuild).
     */
    boolean needsResort;
    private final ArrayList<PipeNetwork.Endpoint> ordinary = new ArrayList<>();
    ArrayList<PipeNetwork.Endpoint> destinations = ordinary;
    private ArrayList<PipeNetwork.Endpoint>[] numbered;
    ChannelSchedule[] schedules;
    int remaining = Integer.MAX_VALUE;
    boolean emptyItemScan;

    ChannelSchedule schedule(int side) {
        if (schedules == null) schedules = new ChannelSchedule[6];
        if (schedules[side] == null) schedules[side] = new ChannelSchedule();
        return schedules[side];
    }

    void select(int channel) {
        selectedChannel = channel;
        destinations = channel == 0 ? ordinary : numbered == null || numbered[channel] == null
                ? EMPTY : numbered[channel];
        if (destinationsFarthest != null) destinationsFarthest.clear();
    }

    private static final ArrayList<PipeNetwork.Endpoint> EMPTY = new ArrayList<>();

    @SuppressWarnings("unchecked")
    private void splitChannels() {
        numbered = null;
        int keep = 0;
        for (int i=0; i<ordinary.size(); i++) {
            var endpoint = ordinary.get(i);
            int channel = endpoint.channel;
            if (channel == 0) {
                if (keep != i) ordinary.set(keep,endpoint);
                keep++;
            } else {
                if (numbered == null) numbered = new ArrayList[com.daisychain.block.ChannelFace.LIMIT];
                if (numbered[channel] == null) numbered[channel] = new ArrayList<>();
                numbered[channel].add(endpoint);
            }
        }
        while (ordinary.size() > keep) ordinary.remove(ordinary.size()-1);
    }
    /** The same destinations for "farthest first": highest priority first, then farthest first within a priority. */
    private ArrayList<PipeNetwork.Endpoint> destinationsFarthest;
    /**
     * Step 84, energy pipes: route tier per network endpoint (by Endpoint.index; -1 = can't be reached), the best of them
     * (what this pipe's pull sides run at), and the FE cap per route tier for the transfer in progress. Set by bindTo.
     */
    byte[] routeTier = new byte[0];
    int bestRouteTier;
    int[] tierCap; // a row of EnergyTransfer's shared table: read only
    // Only routes slower than the input need separate accounting. Indexed by input side and
    // stable endpoint index, so changing priority does not buy another allowance.
    private int[][] routeSent;

    /**
     * Step 109: energy that other blocks push into a pull side (a Flux Point, cables, generators that push) shares that
     * side's speed with what the side pulls itself. Per side: start of the current speed window (game tick), FE used in
     * it, and the last tick anything was pushed in (the status shows Moving for a second after that).
     */
    final long[] energyWindowStart = {Long.MIN_VALUE / 2, Long.MIN_VALUE / 2, Long.MIN_VALUE / 2,
            Long.MIN_VALUE / 2, Long.MIN_VALUE / 2, Long.MIN_VALUE / 2};
    final int[] energyUsed = new int[6];
    final long[] energyPushTick = {Long.MIN_VALUE / 2, Long.MIN_VALUE / 2, Long.MIN_VALUE / 2,
            Long.MIN_VALUE / 2, Long.MIN_VALUE / 2, Long.MIN_VALUE / 2};
    /**
     * Step 109: true while this pipe is moving something. A block that pushes energy back into this pipe from inside
     * that move (directly or through other blocks) is refused, so the transfer state below is never used twice at once
     * and nothing can loop.
     */
    boolean busy;
    /** Step 116: what /daisychain lag measured for this pipe so far; null when no measurement runs (almost always). */
    @Nullable
    LagProbe.Sample lag;
    /** Step 109: stands in for the pushing block during a push (reused, no allocation). */
    final EnergyTransfer.PushSource pushSource = new EnergyTransfer.PushSource();

    @SuppressWarnings("unchecked")
    private final CapCache<IItemHandler>[] sourceCaches = new CapCache[6];
    final int[] slotCursor = new int[6];
    final ItemTransfer.Scan[] itemScans = new ItemTransfer.Scan[6];
    // Use separate scan positions for each side and tank family. Most pipes never need these.
    private int[] tankCursor;

    int firstTank(int cursor, int size) {
        return tankCursor != null && tankCursor[cursor] < size ? tankCursor[cursor] : 0;
    }

    void rememberTank(int cursor, int next) {
        if (next == 0 && tankCursor == null) {
            return;
        }
        if (tankCursor == null) {
            tankCursor = new int[6 * (1 + Chemicals.TYPES)];
        }
        tankCursor[cursor] = next;
    }
    @SuppressWarnings("unchecked")
    private final CapCache<IFluidHandler>[] fluidSourceCaches = new CapCache[6];
    @SuppressWarnings("unchecked")
    private final CapCache<IEnergyStorage>[] energySourceCaches = new CapCache[6];
    /** Step F96: chemical handler caches per side (opaque, from compat.Chemicals.newCache: one per chemical type). */
    private final Object[] chemicalSourceCaches = new Object[6];

    /**
     * Review R4: one bit per side whose neighbor block is in another chunk than this pipe. Only those sides need a
     * "really loaded" check before their block is looked at; the pipe's own chunk is loaded while this object exists.
     */
    private final int crossChunkMask;
    /**
     * Decision 1 (zerobit, 2026-11-09): the pipe's chunk (as ChunkPos.asLong), to ask "do blocks tick here?" before
     * the pipe runs (NetworkManager.runExtractor).
     */
    final long chunkKey;

    Extractor(BlockPos pos) {
        Arrays.fill(resourceLastRun, Long.MIN_VALUE / 2);
        this.pos = pos;
        this.chunkKey = ChunkPos.asLong(pos);
        int mask = 0;
        for (Direction side : Direction.values()) {
            if (((pos.getX() + side.getStepX()) >> 4) != (pos.getX() >> 4)
                    || ((pos.getZ() + side.getStepZ()) >> 4) != (pos.getZ() >> 4)) {
                mask |= 1 << side.get3DDataValue();
            }
        }
        this.crossChunkMask = mask;
    }

    /**
     * Review R4: false if the block on this side sits in a neighboring chunk that isn't really loaded yet. Asking for
     * its inventory then would make the server wait for that chunk; the side just tries again on its next turn.
     */
    private boolean neighborLoaded(ServerLevel level, Direction side) {
        return (crossChunkMask & (1 << side.get3DDataValue())) == 0
                || Loaded.chunk(level, (pos.getX() + side.getStepX()) >> 4, (pos.getZ() + side.getStepZ()) >> 4) != null;
    }

    @Nullable
    IItemHandler source(ServerLevel level, Direction side) {
        if (!neighborLoaded(level, side)) {
            return null;
        }
        int i = side.get3DDataValue();
        CapCache<IItemHandler> cache = sourceCaches[i];
        if (cache == null) {
            cache = CapCache.create(ForgeCapabilities.ITEM_HANDLER, level, pos.relative(side), side.getOpposite(),
                    this::isRegistered, this::wakeIdleSides);
            sourceCaches[i] = cache;
        }
        return cache.getCapability();
    }

    /** The fluid handler of the block on this side (fluid pipes), cached. Null if it has none or isn't loaded. */
    @Nullable
    IFluidHandler fluidSource(ServerLevel level, Direction side) {
        if (!neighborLoaded(level, side)) {
            return null;
        }
        int i = side.get3DDataValue();
        CapCache<IFluidHandler> cache = fluidSourceCaches[i];
        if (cache == null) {
            cache = CapCache.create(ForgeCapabilities.FLUID_HANDLER, level, pos.relative(side),
                    side.getOpposite(), this::isRegistered, this::wakeIdleSides);
            fluidSourceCaches[i] = cache;
        }
        return cache.getCapability();
    }

    /**
     * Step F96 (port of 172): the handler of one chemical type (0 gas, 1 infusion, 2 pigment, 3 slurry) of the block on this side (gas
     * pipes), cached, as an opaque object for ChemicalTransfer. Null if it has none, isn't loaded, or gas is off.
     */
    @Nullable
    Object chemicalSource(ServerLevel level, Direction side, int type) {
        if (!neighborLoaded(level, side)) {
            return null;
        }
        int i = side.get3DDataValue();
        Object cache = chemicalSourceCaches[i];
        if (cache == null) {
            cache = Chemicals.newCache(level, pos.relative(side), side.getOpposite(), this::isRegistered,
                    this::wakeIdleSides);
            if (cache == null) {
                return null;
            }
            chemicalSourceCaches[i] = cache;
        }
        return Chemicals.handler(cache, type);
    }

    /** Step F96: true if the block on this side offers any chemical type. */
    boolean hasChemicalSource(ServerLevel level, Direction side) {
        for (int type = 0; type < Chemicals.TYPES; type++) {
            if (chemicalSource(level, side, type) != null) {
                return true;
            }
        }
        return false;
    }

    /** The energy storage of the block on this side (energy pipes), cached. Null if it has none or isn't loaded. */
    @Nullable
    IEnergyStorage energySource(ServerLevel level, Direction side) {
        if (!neighborLoaded(level, side)) {
            return null;
        }
        int i = side.get3DDataValue();
        CapCache<IEnergyStorage> cache = energySourceCaches[i];
        if (cache == null) {
            cache = CapCache.create(ForgeCapabilities.ENERGY, level, pos.relative(side),
                    side.getOpposite(), this::isRegistered, this::wakeIdleSides);
            energySourceCaches[i] = cache;
        }
        return cache.getCapability();
    }

    /** Caches stop reporting once this pipe no longer has pulling sides (removed from the manager). */
    private boolean isRegistered() {
        return index >= 0;
    }

    /**
     * Review R8 (Forge only): this pipe stopped pulling or was removed. Takes the source caches' listeners off the
     * blocks next to it; if it pulls again, the caches are simply made again.
     */
    void releaseCaches() {
        for (int i = 0; i < 6; i++) {
            if (sourceCaches[i] != null) {
                sourceCaches[i].release();
                sourceCaches[i] = null;
            }
            if (fluidSourceCaches[i] != null) {
                fluidSourceCaches[i].release();
                fluidSourceCaches[i] = null;
            }
            if (energySourceCaches[i] != null) {
                energySourceCaches[i].release();
                energySourceCaches[i] = null;
            }
            if (chemicalSourceCaches[i] != null) {
                Chemicals.releaseCache(chemicalSourceCaches[i]); // step F96
                chemicalSourceCaches[i] = null;
            }
        }
    }

    /**
     * True if the block on this side offers anything this pipe can pull (any of the three for universal pipes).
     * Only asked when a side moved nothing, to decide whether it may sleep. Each check is a cached lookup.
     */
    boolean hasAnySource(ServerLevel level, Direction side) {
        try {
            return switch (kind) {
                case FLUID -> fluidSource(level, side) != null;
                case GAS -> hasChemicalSource(level, side);
                case ENERGY -> energySource(level, side) != null;
                case UNIVERSAL -> source(level, side) != null || fluidSource(level, side) != null
                        || hasChemicalSource(level, side) || energySource(level, side) != null;
                default -> source(level, side) != null;
            };
        } catch (RuntimeException e) {
            return true; // its lookup threw (the transfer reported it): something is there, so try again later
        }
    }

    /**
     * Sides asleep because nothing was next to them (step 34): run them again soon. Called when a neighbor changes,
     * and by the source caches when Forge invalidates a neighbor's capability (not per tick). Cheap when no side is
     * idle.
     */
    void wakeIdleSides() {
        if (idleMask == 0) {
            return;
        }
        for (int i = 0; i < 6; i++) {
            if ((idleMask & (1 << i)) != 0) {
                sideNextRun[i] = 0;
                // Step F106: really look again. The caches remember "nothing here" for up to 20 ticks, and a block that
                // only just started offering something (a Mekanism tower that formed) tells us once.
                if (sourceCaches[i] != null) {
                    sourceCaches[i].forgetEmpty();
                }
                if (fluidSourceCaches[i] != null) {
                    fluidSourceCaches[i].forgetEmpty();
                }
                if (energySourceCaches[i] != null) {
                    energySourceCaches[i].forgetEmpty();
                }
                if (chemicalSourceCaches[i] != null) {
                    Chemicals.forgetEmpty(chemicalSourceCaches[i]);
                }
            }
        }
        idleMask = 0;
        nextRun = 0;
    }

    /**
     * Called only when the network changed, never per tick. Sorts destinations by distance along the
     * pipes (number of pipe steps), breaking ties by straight-line distance.
     */
    void bindTo(PipeNetwork network) {
        if (sortedFor != network) {
            routeSent = null; // endpoint indices belong to this network
            network.boundExtractors.add(this); // a re-sort of the same network (step 117) must not add it twice
        }
        sortedFor = network;
        needsResort = false;
        Arrays.fill(itemScans, null);
        Arrays.fill(overflowTurns, null);
        destinations.clear();
        network.orderDestinations(pos, destinations); // step 39: no per-pipe sort or garbage
        splitChannels();
        if (destinationsFarthest != null) {
            destinationsFarthest.clear();
        }
        if (network.hasTiers()) {
            int endpointCount = network.endpointCount();
            if (routeTier.length < endpointCount) {
                routeTier = new byte[endpointCount];
            }
            bestRouteTier = network.routeTiers(pos, routeTier);
        } else {
            bestRouteTier = 0;
        }
        Arrays.fill(sideBackoff, 1);
    }

    /** Reverse distances within each priority only when a side actually uses Far. */
    ArrayList<PipeNetwork.Endpoint> farthestFirst() {
        if (destinations.size() < 2) {
            return destinations;
        }
        if (destinationsFarthest == null) {
            destinationsFarthest = new ArrayList<>(destinations.size());
        } else if (!destinationsFarthest.isEmpty()) {
            return destinationsFarthest;
        }
        int start = 0;
        while (start < destinations.size()) {
            int end = PipeNetwork.priorityEnd(destinations, start);
            for (int i = end - 1; i >= start; i--) {
                destinationsFarthest.add(destinations.get(i));
            }
            start = end;
        }
        return destinationsFarthest;
    }

    /**
     * The speed level a pull side runs at: its upgrade, or for energy pipes (step 84) the tier of its best route.
     */
    int speedTier(@Nullable PipeDataBlockEntity data, Direction side) {
        if (kind == PipeKind.ENERGY) {
            return sortedFor != null && sortedFor.valid ? bestRouteTier : 0;
        }
        return data != null ? data.upgradeLevel(side) : 0;
    }

    /**
     * Energy pipes: the most FE this transfer may still send to this destination, from the tier of the route to it
     * (tierCap, set at the start of the transfer) minus what it already got. Integer.MAX_VALUE where routes don't
     * apply (universal pipes).
     */
    int routeCap(int side, PipeNetwork.Endpoint destination) {
        if (kind != PipeKind.ENERGY) {
            return Integer.MAX_VALUE;
        }
        int index = destination.index;
        int tier = index >= 0 && index < routeTier.length ? routeTier[index] : -1;
        int[] sent = routeSent == null ? null : routeSent[side];
        return tier < 0 ? 0 : Math.max(0, tierCap[tier] - (sent == null ? 0 : sent[destination.physicalIndex < 0 ? index : destination.physicalIndex]));
    }

    void addRouteSent(int side, PipeNetwork.Endpoint destination, int amount) {
        if (kind != PipeKind.ENERGY || amount <= 0 || routeTier[destination.index] == bestRouteTier) {
            return;
        }
        if (routeSent == null) {
            routeSent = new int[6][];
        }
        if (routeSent[side] == null) {
            routeSent[side] = new int[routeTier.length];
        }
        routeSent[side][destination.physicalIndex < 0 ? destination.index : destination.physicalIndex] += amount;
    }

    /**
     * Step 109: FE this side may still move in its current speed window (perTransfer per interval ticks), pulled and
     * pushed in together. Starts a new window when the old one has passed.
     */
    int energyAllowance(int side, long now, int interval, int perTransfer) {
        if (now >= energyWindowStart[side] + Math.max(1, interval) || now < energyWindowStart[side]) {
            energyWindowStart[side] = now;
            energyUsed[side] = 0;
            if (routeSent != null && routeSent[side] != null) {
                Arrays.fill(routeSent[side], 0);
            }
        }
        return Math.max(0, perTransfer - energyUsed[side]);
    }

    /** Step 109: counts FE moved by this side in its current speed window (never more than the window allows). */
    void addEnergyUsed(int side, int amount) {
        if (amount > 0) {
            energyUsed[side] = (int) Math.min(Integer.MAX_VALUE, (long) energyUsed[side] + amount);
        }
    }

    /** Step 108: sets the status of every resource of a side (redstone and "nothing attached" apply to all of them). */
    void setStatus(int side, int status) {
        for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
            sideStatus[resource * 6 + side] = (byte) status;
        }
    }

    /** Settings, upgrades or sides changed: every side runs again on the next tick. */
    void wake() {
        // Step F114 (Forge only): sides that slept with nothing to pull from look again for real on their next run. The
        // caches remember "nothing here" for up to 20 ticks; if a block started offering something and said so once
        // between this wake and that run, wakeIdleSides found no idle side to wake and the side went back to sleep for
        // good (council review 2026-11-30). Only on settings changes and rebuilds, never per tick.
        for (int i = 0; i < 6; i++) {
            if ((idleMask & (1 << i)) != 0) {
                if (sourceCaches[i] != null) {
                    sourceCaches[i].forgetEmpty();
                }
                if (fluidSourceCaches[i] != null) {
                    fluidSourceCaches[i].forgetEmpty();
                }
                if (energySourceCaches[i] != null) {
                    energySourceCaches[i].forgetEmpty();
                }
                if (chemicalSourceCaches[i] != null) {
                    Chemicals.forgetEmpty(chemicalSourceCaches[i]);
                }
            }
        }
        if (schedules != null) {
            for (int side = 0; side < schedules.length; side++) {
                if (schedules[side] == null) continue;
                var face = data == null ? null : data.channels(Direction.from3DDataValue(side));
                if (face == null || face.paused() || face.pulls() == 0) stuckSince[side] = 0;
                if (face == null) schedules[side] = null;
                else schedules[side].wake();
            }
        }
        idleMask = 0;
        nextRun = 0;
        Arrays.fill(itemScans, null);
        Arrays.fill(sideNextRun, 0L);
        Arrays.fill(sideBackoff, 1);
        // A destination wake must not consume an input pulse waiting for its cooldown.
        pendingPulse &= extractMask;
    }
}
