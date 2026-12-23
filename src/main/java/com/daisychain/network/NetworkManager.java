package com.daisychain.network;

import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;
import com.daisychain.block.EnergyPipeBlock;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.ChannelFace;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.RedstoneMode;
import com.daisychain.block.SideState;
import com.daisychain.config.DaisychainConfig;
import com.daisychain.config.UpgradeSpeeds;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2BooleanMap;
import it.unimi.dsi.fastutil.objects.Reference2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import javax.annotation.Nullable;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Keeps track of pipe networks in one dimension.
 * Networks are built lazily (the first time something asks) and dropped when
 * any pipe in them, or next to them, changes. Nothing here runs every tick.
 */
public final class NetworkManager {
    private static final Map<ServerLevel, NetworkManager> MANAGERS = new IdentityHashMap<>();
    private static final Direction[] DIRECTIONS = Direction.values();
    /** Chunk events that arrived off the server thread; handled at the start of the next server tick. */
    private static final Queue<PendingChunkEvent> PENDING_CHUNK_EVENTS = new ConcurrentLinkedQueue<>();
    /** Review R17: the highest ticket level at which a chunk counts as loaded (what ServerChunkCache.hasChunk uses). */
    private static final int LOADED_TICKET_LEVEL = ChunkLevel.byStatus(FullChunkStatus.FULL);
    // Review R17: what onTicketLevel did since the last /daisychain stats, for the whole server: calls, calls where the
    // level crossed the loaded line, those for a chunk with pipes, and networks dropped because of it.
    private static long ticketChanges;
    private static long ticketLineCrossings;
    private static long ticketChunksNoted;
    private static long ticketNetworksDropped;
    /** Step 111: chunk loads/unloads for the neighbor watches; always handled at the start of the next server tick. */
    private static final Queue<PendingWatchEvent> PENDING_WATCH_EVENTS = new ConcurrentLinkedQueue<>();

    private final ServerLevel level;
    private final Long2ObjectOpenHashMap<PipeNetwork> networkByPipe = new Long2ObjectOpenHashMap<>();
    private final ReferenceOpenHashSet<PipeNetwork> networks = new ReferenceOpenHashSet<>();
    /** For each chunk: networks that have pipes in it or stop at its edge waiting for it to load. */
    private final Long2ObjectOpenHashMap<ReferenceArrayList<PipeNetwork>> networksByChunk = new Long2ObjectOpenHashMap<>();
    /** Pipes with at least one pulling side, registered by their block entity. */
    final Long2ObjectOpenHashMap<Extractor> extractorsByPos = new Long2ObjectOpenHashMap<>();
    private final ObjectArrayList<Extractor> extractors = new ObjectArrayList<>();
    /** Step 111: block entities next to our pipes whose capability changes we listen to, by chunk, then position. */
    private final Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<NeighborWatch>> watchesByChunk = new Long2ObjectOpenHashMap<>();
    /**
     * Review R5: networks with an insert side that follows redstone but couldn't read its signal when the network was
     * built (the area around its pipe wasn't loaded yet). Looked at again once a second (tick); almost always empty.
     */
    private final ReferenceArrayList<PipeNetwork> unknownRedstone = new ReferenceArrayList<>();
    /**
     * Review R17 (2026-11-10): chunks with pipes (or that a network waits for) whose ticket went across the loaded
     * line since the last look. Filled by onTicketLevel, emptied by settleTicketCrossings; nearly always empty.
     */
    private final LongOpenHashSet ticketCrossings = new LongOpenHashSet();
    /** Review R17: networks picked to be dropped while a chunk's list is read (reused; empty between uses). */
    private final ReferenceArrayList<PipeNetwork> ticketScratch = new ReferenceArrayList<>();
    /** Review R4: the chunk build() last read from (pipes sit next to each other, so this nearly always hits). */
    @Nullable
    private LevelChunk buildChunk;
    private int buildChunkX;
    private int buildChunkZ;

    /**
     * Step 119 (review R10): destination capability caches by target position, one map per target face; kept across
     * rebuilds (see PipeNetwork.TargetCaps). Unused ones are dropped by sweepTargetCaps.
     */
    @SuppressWarnings("unchecked")
    final Long2ObjectOpenHashMap<PipeNetwork.TargetCaps>[] targetCaps = new Long2ObjectOpenHashMap[6];
    /** Caches whose last network let go; sweepTargetCaps drops them if nobody took them back within a few seconds. */
    private final ObjectArrayList<PipeNetwork.TargetCaps> releasedCaps = new ObjectArrayList<>();
    private final LongArrayList releasedKeys = new LongArrayList();
    private final ByteArrayList releasedFaces = new ByteArrayList();
    private static final int CAPS_KEEP_TICKS = 100;
    /**
     * Between beginPaste and endPaste: the networks with changed insert settings, and whether a priority changed there.
     * Null when no paste is running.
     */
    @Nullable
    private Reference2BooleanOpenHashMap<PipeNetwork> pasted;

    private NetworkManager(ServerLevel level) {
        this.level = level;
        for (int i = 0; i < 6; i++) {
            targetCaps[i] = new Long2ObjectOpenHashMap<>();
        }
    }

    /** Step 119: the shared caches for this endpoint's target (created if new); counts the endpoint's network as a user. */
    private void claimCaps(PipeNetwork.Endpoint endpoint) {
        int face = endpoint.targetSide().get3DDataValue();
        long key = endpoint.targetPos().asLong();
        PipeNetwork.TargetCaps caps = targetCaps[face].get(key);
        if (caps == null) {
            caps = new PipeNetwork.TargetCaps();
            targetCaps[face].put(key, caps);
        }
        caps.users++;
        endpoint.caps = caps;
    }

    /** Step 119: a network was invalidated; its endpoints stop using their caches (kept a while for the rebuild). */
    private void releaseCaps(PipeNetwork network) {
        long now = level.getGameTime();
        for (int i = 0; i < network.endpoints.size(); i++) {
            PipeNetwork.Endpoint endpoint = network.endpoints.get(i);
            PipeNetwork.TargetCaps caps = endpoint.caps;
            if (caps == null || caps.users <= 0) {
                continue;
            }
            if (--caps.users == 0) {
                caps.releasedAt = now;
                if (!caps.listed) {
                    caps.listed = true;
                    releasedCaps.add(caps);
                    releasedKeys.add(endpoint.targetPos().asLong());
                    releasedFaces.add((byte) endpoint.targetSide().get3DDataValue());
                }
            }
        }
    }

    /** Step 119: once every CAPS_KEEP_TICKS, drops caches no network has used for that long. Not per tick. */
    private void sweepTargetCaps(long now) {
        for (int i = releasedCaps.size() - 1; i >= 0; i--) {
            PipeNetwork.TargetCaps caps = releasedCaps.get(i);
            // Step P58: a held block's caches (and its hold) are kept too, so a later rebuild still finds the hold.
            boolean keepListed = caps.users == 0 && (now - caps.releasedAt < CAPS_KEEP_TICKS || caps.failedUntil > now
                    || caps.chemicalFailedUntil > now);
            if (keepListed) {
                continue;
            }
            if (caps.users == 0) {
                Long2ObjectOpenHashMap<PipeNetwork.TargetCaps> map = targetCaps[releasedFaces.getByte(i)];
                long key = releasedKeys.getLong(i);
                if (map.get(key) == caps) {
                    map.remove(key);
                }
            }
            caps.listed = false;
            int last = releasedCaps.size() - 1; // swap-remove
            releasedCaps.set(i, releasedCaps.get(last));
            releasedKeys.set(i, releasedKeys.getLong(last));
            releasedFaces.set(i, releasedFaces.getByte(last));
            releasedCaps.remove(last);
            releasedKeys.removeLong(last);
            releasedFaces.removeByte(last);
        }
    }

    public static NetworkManager get(ServerLevel level) {
        return MANAGERS.computeIfAbsent(level, NetworkManager::new);
    }

    /** Like get, but never creates a manager (used during unload/shutdown). */
    @Nullable
    public static NetworkManager getExisting(ServerLevel level) {
        return MANAGERS.get(level);
    }

    // ---------------------------------------------------------------- pulling sides

    /** Registers, updates or (with mask 0) removes the pulling sides of the pipe at pos. */
    public void setExtractor(BlockPos pos, int extractMask, @Nullable PipeDataBlockEntity data) {
        long key = pos.asLong();
        Extractor extractor = extractorsByPos.get(key);
        // Step 161: a redstone pipe's pull sides read a signal; they never pull items, fluids or energy.
        if (extractMask == 0 || data == null || BasePipeBlock.kindOf(data.getBlockState()).isRedstone()) {
            if (extractor != null) {
                extractorsByPos.remove(key);
                removeFromList(extractor);
            }
            return;
        }
        if (extractor == null) {
            extractor = new Extractor(pos.immutable());
            extractor.index = extractors.size();
            extractors.add(extractor);
            extractorsByPos.put(key, extractor);
        }
        extractor.extractMask = extractMask;
        extractor.data = data;
        extractor.kind = BasePipeBlock.kindOf(data.getBlockState());
        extractor.cachedState = null; // read the pipe's block state again on its next run
        extractor.wake();
    }

    /** A block next to this pipe changed: pull sides asleep with nothing to pull from look again (step 34). */
    public void onNeighborChanged(BlockPos pos) {
        Extractor extractor = extractorsByPos.get(pos.asLong());
        if (extractor != null) {
            extractor.wakeIdleSides();
            extractor.recheckHolds(); // step P58: a held side looks whether its block was replaced
        }
    }

    /** A pull side's settings changed: run it again soon. */
    public void wakeExtractor(BlockPos pos) {
        Extractor extractor = extractorsByPos.get(pos.asLong());
        if (extractor != null) {
            extractor.wake();
        }
    }

    /**
     * A neighbor of a pipe with settings changed; its redstone signal may have changed.
     * Never lets a redstone clock make a side run faster than its normal interval.
     */
    public void onRedstoneMaybeChanged(BlockPos pos) {
        updateInsertRedstone(pos);
        Extractor extractor = extractorsByPos.get(pos.asLong());
        if (extractor == null) {
            return;
        }
        if (!signalReadable(pos)) {
            return; // part of the area around the pipe isn't loaded: keep the last known state
        }
        boolean powered = level.hasNeighborSignal(pos);
        if (extractor.poweredKnown && powered == extractor.lastPowered) {
            return;
        }
        boolean rising = extractor.poweredKnown && powered;
        extractor.poweredKnown = true;
        extractor.lastPowered = powered;
        PipeDataBlockEntity data = extractor.data;
        long now = level.getGameTime();
        long next = Long.MAX_VALUE;
        for (Direction direction : DIRECTIONS) {
            int i = direction.get3DDataValue();
            if ((extractor.extractMask & (1 << i)) != 0) {
                if (data != null && data.channels(direction) != null) {
                    extractor.schedule(i).signalChanged(data.channels(direction), rising,
                            extractor.speedTier(data, direction));
                    // Now, not 0: a signal change isn't a wake to spread out.
                    extractor.sideNextRun[i] = Math.min(extractor.sideNextRun[i], now);
                    next = Math.min(next, extractor.sideNextRun[i]);
                    continue;
                }
                if (rising && data != null && data.redstoneMode(direction) == RedstoneMode.PULSE) {
                    extractor.pendingPulse |= 1 << i;
                }
                int tier = extractor.speedTier(data, direction);
                int interval = data == null ? UpgradeSpeeds.interval(extractor.kind, tier)
                        : sideInterval(extractor, data, direction, tier);
                long earliest = Math.max(now, extractor.sideLastRun[i] + interval);
                extractor.sideNextRun[i] = Math.min(extractor.sideNextRun[i], earliest);
                extractor.sideBackoff[i] = 1;
            }
            next = Math.min(next, extractor.sideNextRun[i]);
        }
        extractor.nextRun = next;
    }

    /**
     * Step 40: insert sides with a redstone mode on the pipe at pos follow its signal. Only that pipe's endpoints in the
     * network's (usually empty) redstone list are touched. A destination that just opened wakes the network's pulling
     * pipes, which may have slowed down while everything was refused.
     */
    private void updateInsertRedstone(BlockPos pos) {
        PipeNetwork network = networkByPipe.get(pos.asLong());
        if (network == null || !network.valid || network.redstoneEndpoints.isEmpty()) {
            return;
        }
        int powered = -1; // read once, only if this pipe has such a side
        boolean opened = false;
        for (int i = 0; i < network.redstoneEndpoints.size(); i++) {
            PipeNetwork.Endpoint endpoint = network.redstoneEndpoints.get(i);
            if (!endpoint.pipePos().equals(pos)) {
                continue;
            }
            if (powered < 0) {
                if (!signalReadable(pos)) {
                    return;
                }
                powered = level.hasNeighborSignal(pos) ? 1 : 0;
            }
            boolean wasBlocked = endpoint.redstoneBlocked();
            endpoint.setPowered(powered == 1);
            if (wasBlocked && !endpoint.redstoneBlocked()) {
                opened = true;
            }
        }
        if (opened) {
            for (int i = 0; i < network.boundExtractors.size(); i++) {
                network.boundExtractors.get(i).wake();
            }
        }
    }

    /**
     * True if every chunk within 2 blocks of pos is loaded. Reading a redstone signal looks at the 6 neighbors and, for
     * solid blocks, their neighbors too; with this check that can never load a chunk (border chunks can have unloaded
     * neighbors).
     */
    private boolean signalReadable(BlockPos pos) {
        return Loaded.around(level, pos, 2); // review R4: really loaded, not just ticketed
    }

    private void removeFromList(Extractor extractor) {
        int index = extractor.index;
        if (index < 0 || index >= extractors.size() || extractors.get(index) != extractor) {
            return;
        }
        Extractor last = extractors.remove(extractors.size() - 1);
        if (last != extractor) {
            extractors.set(index, last);
            last.index = index;
        }
        extractor.index = -1;
    }

    /** Step 108: a pull side's status after one transfer of one resource. */
    private static int status(int moved, boolean noDestination, boolean sawItems) {
        if (moved > 0) {
            return SideStatus.MOVING;
        }
        if (noDestination) {
            return SideStatus.NO_DESTINATION;
        }
        return sawItems ? SideStatus.WAITING : SideStatus.NOTHING_TO_PULL;
    }

    /**
     * Step 108: what this pull side did last time it ran (SideStatus), for one resource, or for all of the pipe's
     * resources together when resource is -1 (the most useful one wins). A few array reads; called by the open Pull
     * side screen (each tick) and by Jade (a few times a second), never by the transfer itself.
     */
    public int sideStatus(BlockPos pos, Direction side, int resource) {
        return sideStatus(pos,side,resource,-1);
    }

    /** A menu follows its own number. An ordinary side still uses the original resource summary. */
    public int sideStatus(BlockPos pos, Direction side, int resource, int channel) {
        Extractor extractor = extractorsByPos.get(pos.asLong());
        if (extractor == null) {
            return SideStatus.STARTING;
        }
        int i = side.get3DDataValue();
        PipeDataBlockEntity data = extractor.data;
        var face = data == null ? null : data.channels(side);
        if (face != null) {
            if (face.paused()) return SideStatus.FACE_PAUSED;
            if (face.pulls() == 0) return SideStatus.CHANNEL_OFF;
            if (channel >= 0 && resource >= 0) {
                if (!face.runs(channel,false)) return SideStatus.CHANNEL_OFF;
                var rule = face.rule(channel);
                if (!face.allows(channel,resource,false)) return SideStatus.SWITCHED_OFF;
                if (extractor.schedules == null || extractor.schedules[i] == null) return SideStatus.STARTING;
                var schedule = extractor.schedules[i];
                int k = resource*ChannelFace.LIMIT+channel;
                RedstoneMode mode = rule.redstoneMode(side);
                if (mode != RedstoneMode.PULSE && !schedule.permitted(extractor,mode,k,false))
                    return SideStatus.REDSTONE_OFF;
                // Asleep with nothing next to it: "Moving" is only true while something pushes energy in.
                if (resource == PipeKind.ENERGY_RES && (extractor.idleMask & 1 << i) != 0
                        && level.getGameTime() - extractor.energyPushTick[i] > PUSH_STATUS_TICKS)
                    return SideStatus.NO_SOURCE;
                return SideStatus.valid(schedule.status[k]);
            }
        }
        if (resource >= 0) {
            if (data != null && !data.pullsResource(side, resource)) {
                return SideStatus.SWITCHED_OFF;
            }
            return storedStatus(extractor, resource, i);
        }
        int best = -1;
        for (int r = 0; r < PipeKind.RESOURCE_COUNT; r++) {
            if (!extractor.kind.carries(r) || (data != null && !data.pullsResource(side, r))) {
                continue;
            }
            int status = storedStatus(extractor, r, i);
            best = best < 0 ? status : SideStatus.better(best, status);
        }
        return best < 0 ? SideStatus.SWITCHED_OFF : best;
    }

    /** Step 109: a side that had energy pushed into it in the last second shows Moving, whatever its own pull found. */
    private int storedStatus(Extractor extractor, int resource, int side) {
        if (resource == PipeKind.ENERGY_RES && level.getGameTime() - extractor.energyPushTick[side] <= PUSH_STATUS_TICKS) {
            return SideStatus.MOVING;
        }
        return SideStatus.valid(extractor.sideStatus[resource * 6 + side]);
    }

    // ---------------------------------------------------------------- energy pushed into pull sides (step 109)

    /** Ticks a pull side shows Moving after energy was last pushed into it. */
    private static final int PUSH_STATUS_TICKS = 20;
    /** Review R5: how often redstone-controlled sides look again while their signal can't be read yet. */
    private static final int SIGNAL_RETRY_TICKS = 20;
    /** Decision 1: how often a pulling pipe in a chunk that isn't ticking checks whether it ticks again. */
    private static final int NOT_TICKING_RETRY_TICKS = 20;

    /**
     * Energy a block pushes into a pull side of an energy or universal pipe (a Flux Point only pushes and never lets
     * energy be pulled; many generators and cables push too). The FE goes straight on to the network's destinations
     * by the side's own rules and speed, shared with what the side pulls; the pipe keeps none, so whatever isn't
     * taken stays in the pushing block. Called from other mods' code, outside our tick (not counted in the tick budget,
     * bounded by the side's speed and max_handler_calls_per_transfer). Returns the FE taken.
     * 26.1 (step P9): moves inside transaction (see the public receivePushedEnergy).
     */
    private int pushInto(Extractor extractor, Direction side, int maxReceive, TransactionContext transaction) {
        PipeDataBlockEntity data = extractor.data;
        PipeNetwork network = pushNetwork(extractor);
        if (network == null || data == null || extractor.cachedState == null
                || extractor.cachedState.getValue(BasePipeBlock.propertyFor(side)) != SideState.EXTRACT) {
            return 0;
        }
        int s = side.get3DDataValue();
        int tier = extractor.speedTier(data, side);
        ChannelFace face = data.channels(side);
        final int energy = PipeKind.ENERGY_RES;
        long now = level.getGameTime();
        int callsLeft = DaisychainConfig.MAX_HANDLER_CALLS_PER_TRANSFER.getAsInt();
        ChannelSchedule schedule = face == null ? null : extractor.schedule(s);
        extractor.busy = true;
        try {
            for (int n=0; n<(face == null ? 1 : ChannelFace.LIMIT) && callsLeft>0; n++) {
                int channel = face == null ? 0 : (schedule.cursor[energy]+n)%ChannelFace.LIMIT;
                int k = energy*ChannelFace.LIMIT+channel;
                if (face != null && !mayPush(extractor,face,schedule,channel,now)) continue;
                var rule = face == null ? data : face.rule(channel);
                int batch = rule.batch(side,energy);
                int limit = UpgradeSpeeds.energyFe(tier);
                if (face == null && batch > 0) limit = Math.min(limit,batch);
                int interval = face == null ? resourceInterval(data,side,energy,tier) : UpgradeSpeeds.energyInterval(tier);
                int allowance = extractor.energyAllowance(s,now,interval,limit);
                if (allowance <= 0) return 0;
                if (batch > 0) allowance = Math.min(allowance,batch);
                if (face != null) extractor.select(channel);
                int moved = EnergyTransfer.push(level,extractor,side,extractor.destinations,
                        rule.allowsSelfFeed(side),Math.min(maxReceive,allowance),
                        rule.fillDestinationTo(side,energy),callsLeft,transaction);
                callsLeft -= extractor.calls;
                if (moved <= 0) continue;
                if (face != null) {
                    face.moved(now, transaction);
                    schedule.pushSnapshot.updateSnapshots(transaction);
                    schedule.cursor[energy] = (channel + 1) % ChannelFace.LIMIT;
                    schedule.status[k] = SideStatus.MOVING;
                    schedule.lastSent[k] = now;
                    extractor.stuckSince[s] = 0;
                }
                extractor.addEnergyUsed(s, moved);
                extractor.energyPushTick[s] = now;
                return moved;
            }
            return 0;
        } catch (RuntimeException e) {
            HandlerFailures.side(extractor,side,e);
            return 0;
        } finally {
            if (face != null) extractor.select(0);
            extractor.busy = false;
        }
    }

    private static boolean mayPush(Extractor e, ChannelFace face, ChannelSchedule schedule, int i, long now) {
        if (!face.allows(i, PipeKind.ENERGY_RES, false)) {
            return false;
        }
        int k = PipeKind.ENERGY_RES * ChannelFace.LIMIT + i;
        var rule = face.rule(i);
        int tier = e.speedTier(e.data, face.side);
        int delay = resourceInterval(rule, face.side, PipeKind.ENERGY_RES, tier);
        // Several blocks can push in one tick, and energyAllowance already holds the side to its speed. Only a slower
        // Send every, or a Batch, makes a channel wait after each send.
        boolean waits = delay > UpgradeSpeeds.energyInterval(tier) || rule.batch(face.side, PipeKind.ENERGY_RES) > 0;
        return (!waits || schedule.lastSent[k] + delay <= now)
                && schedule.permitted(e, rule.redstoneMode(face.side), k, true);
    }

    /**
     * 26.1 port (step P6, P9): a push made inside another mod's transaction. The energy moves into the destinations in
     * transactions nested in that one, so it counts only if the caller commits, and a rolled-back push leaves nothing
     * behind: not in the destinations, not in the side's speed budget. Nothing waits for the commit, so nothing can be
     * lost between the push and the commit (P5 sent the energy on at commit time, when the room could already be gone).
     */
    public int receivePushedEnergy(BlockPos pos, Direction side, int maxReceive, TransactionContext transaction) {
        if (maxReceive <= 0 || MoveBatch.MOVES.groupOpen()) {
            return 0; // step P61: never inside the pipes' shared root (only possible from a capability lookup in it)
        }
        Extractor extractor = pushTarget(pos, side);
        if (extractor == null) {
            return 0;
        }
        long pushTickBefore = extractor.energyPushTick[side.get3DDataValue()]; // step P58
        Transaction nested = Transaction.open(transaction);
        try {
            extractor.energyBudget.updateSnapshots(nested);
            int moved = pushInto(extractor, side, maxReceive, nested);
            if (moved > 0) {
                // 0 can mean a handler failed halfway; rolling back then keeps the destinations as they were.
                try {
                    nested.commit();
                } catch (IllegalStateException e) {
                    // Step P55: a handler left a transaction open on top of ours: rolled back (finally), so nothing
                    // moved, and the pushing block's transaction stays usable.
                    if (!TransactionLeaks.closeLeaks(nested.depth())) {
                        throw e;
                    }
                    HandlerFailures.leak(extractor, side, e);
                    extractor.refundEnergyUsed(side.get3DDataValue(), moved); // step P57: charged in pushInto
                    extractor.energyPushTick[side.get3DDataValue()] = pushTickBefore; // step P58: it didn't move
                    return 0;
                }
            }
            return moved;
        } finally {
            TransactionLeaks.closeQuietly(nested); // step P55: also closes what a handler left open on top
        }
    }

    /** Step 109: the most FE this pull side moves per transfer (shown as the capacity of its energy input). */
    public int pushedEnergyCapacity(BlockPos pos, Direction side) {
        Extractor extractor = extractorsByPos.get(pos.asLong());
        return extractor == null || extractor.data == null ? 0
                : UpgradeSpeeds.energyFe(extractor.speedTier(extractor.data, side));
    }

    /**
     * Step 109: the pulling pipe at pos if this side may take pushed energy now: server thread, the side pulls energy,
     * redstone lets it run (pulse mode never takes pushes), and the pipe isn't already moving something (no loops).
     */
    @Nullable
    private Extractor pushTarget(BlockPos pos, Direction side) {
        if (!level.getServer().isSameThread()) {
            return null;
        }
        Extractor extractor = extractorsByPos.get(pos.asLong());
        if (extractor == null || extractor.busy || !extractor.kind.carries(PipeKind.ENERGY_RES)) {
            return null;
        }
        PipeDataBlockEntity data = extractor.data;
        if (data == null || (extractor.extractMask & (1 << side.get3DDataValue())) == 0
                || (data.channels(side) == null && !data.pullsResource(side, PipeKind.ENERGY_RES))) {
            return null;
        }
        if (!extractor.poweredKnown && signalReadable(extractor.pos)) {
            MoveBatch.flushGroup(); // step P61: reading the signal runs the neighbours' own code
            extractor.lastPowered = level.hasNeighborSignal(extractor.pos);
            extractor.poweredKnown = true;
        }
        if (data.channels(side) != null) {
            var schedule = extractor.schedule(side.get3DDataValue());
            for (int i=0; i<ChannelFace.LIMIT; i++) {
                if (mayPush(extractor,data.channels(side),schedule,i,level.getGameTime())) return extractor;
            }
            return null;
        }
        RedstoneMode mode = data.redstoneMode(side);
        if (!extractor.poweredKnown && (mode == RedstoneMode.ON_WITH_SIGNAL || mode == RedstoneMode.OFF_WITH_SIGNAL)) {
            return null; // step 193 (review R5, as in runExtractor): the signal can't be read yet, so don't guess
        }
        boolean allowed = switch (mode) {
            case ALWAYS -> true;
            case ON_WITH_SIGNAL -> extractor.lastPowered;
            case OFF_WITH_SIGNAL -> !extractor.lastPowered;
            case PULSE -> false;
        };
        return allowed ? extractor : null;
    }

    /** Step 109: the pipe's network with its destinations sorted, the same way runExtractor gets it. Null if not ready. */
    @Nullable
    private PipeNetwork pushNetwork(Extractor extractor) {
        if (!ticketCrossings.isEmpty()) {
            settleTicketCrossings(); // review R17: pushes come in between our ticks; look before sending anything on
        }
        BlockState state = extractor.cachedState;
        PipeNetwork network = extractor.sortedFor;
        if (state == null || network == null || !network.valid) {
            state = Loaded.stateIfLoaded(level, extractor.pos); // review R4
            if (state == null) {
                return null;
            }
            network = state.getBlock() instanceof BasePipeBlock ? getOrBuild(extractor.pos) : null;
            extractor.cachedState = network != null ? state : null;
            if (network == null) {
                return null;
            }
        }
        if (extractor.sortedFor != network || extractor.needsResort) {
            long bindStart = System.nanoTime();
            extractor.bindTo(network);
            peakBinds++;
            peakBindNanos += System.nanoTime() - bindStart;
        }
        return network;
    }

    /** True if this pull side's Keep in source is paused because its source is too big to count (for the screen). */
    public boolean isKeepPaused(BlockPos pos, Direction side, int resource, int channel) {
        return isPaused(pos, side, resource, channel, true);
    }

    /** True if this pull side's Fill destination to skipped a destination too big to count (for the screen). */
    public boolean isFillPaused(BlockPos pos, Direction side, int resource, int channel) {
        return isPaused(pos, side, resource, channel, false);
    }

    /** Numbered channels each have their own answer; an ordinary side has one per resource. */
    private boolean isPaused(BlockPos pos, Direction side, int resource, int channel, boolean keep) {
        Extractor extractor = extractorsByPos.get(pos.asLong());
        if (extractor == null) {
            return false;
        }
        int s = side.get3DDataValue();
        if (extractor.data != null && extractor.data.channels(side) != null) {
            ChannelSchedule schedule = extractor.schedules == null ? null : extractor.schedules[s];
            return schedule != null && ((keep ? schedule.keepPaused : schedule.fillPaused)
                    & 1 << (resource * ChannelFace.LIMIT + channel)) != 0;
        }
        return ((keep ? extractor.keepPausedMask : extractor.fillPausedMask) & Extractor.statusBit(resource, s)) != 0;
    }

    /**
     * True if this insert side's Max stock had to skip its inventory last time because it has too many slots to
     * count (for the Insert side screen). Only looks at an already built network; never builds one. Asked every tick
     * while that screen is open, so only this pipe's destinations are looked at.
     */
    public boolean isStockPaused(BlockPos pos, Direction side, int resource, int channel) {
        PipeNetwork network = networkByPipe.get(pos.asLong());
        if (network == null || !network.valid) {
            return false;
        }
        for (int k = network.insertFrom(pos.asLong()), end = network.insertTo(pos.asLong()); k < end; k++) {
            PipeNetwork.Endpoint endpoint = network.insertAt(k);
            if (endpoint.side() == side && endpoint.channel == channel) {
                return endpoint.stockSkipped(resource);
            }
        }
        return false;
    }

    /**
     * Step 85 (Jade): for the energy pipe at pos, {best route tier, slowest route tier, machines reachable}, or null if
     * there is no energy network there. Uses the routes worked out for its pull sides when it has them; otherwise works
     * them out once (only while someone looks at it).
     */
    @Nullable
    public int[] routeSummary(BlockPos pos) {
        PipeNetwork network = getOrBuild(pos);
        if (network == null || !network.hasTiers()) {
            return null;
        }
        Extractor extractor = extractorsByPos.get(pos.asLong());
        byte[] tiers;
        int best;
        if (extractor != null && extractor.sortedFor == network) {
            tiers = extractor.routeTier;
            best = extractor.bestRouteTier;
        } else {
            tiers = new byte[network.endpointCount()];
            best = network.routeTiers(pos, tiers);
        }
        int slowest = Integer.MAX_VALUE;
        int machines = 0;
        for (int i = 0; i < network.endpointCount() && i < tiers.length; i++) {
            if (network.endpoints().get(i).extract() || tiers[i] < 0) {
                continue;
            }
            machines++;
            slowest = Math.min(slowest, tiers[i]);
        }
        return new int[]{best, machines == 0 ? best : slowest, machines};
    }

    public int extractorCount() {
        return extractors.size();
    }

    // ---------------------------------------------------------------- lag finder (step 116)

    /** The /daisychain lag measurement running in this dimension, or null (almost always). */
    @Nullable
    private LagProbe lagProbe;

    /**
     * Step 116: starts /daisychain lag in this dimension for this many seconds; the report goes to whoever ran it.
     * Returns 0 if it started, or the seconds left of a measurement that is already running (nothing is started).
     */
    public int startLag(net.minecraft.commands.CommandSourceStack source, int seconds) {
        LagProbe running = lagProbe;
        if (running != null) {
            return Math.max(1, (running.targetTicks - running.ticks + 19) / 20);
        }
        lagProbe = new LagProbe(source, seconds);
        return 0;
    }

    /** Step 116: the network this pipe belongs to if it is built right now (never builds one). */
    @Nullable
    PipeNetwork cachedNetworkAt(BlockPos pos) {
        PipeNetwork network = networkByPipe.get(pos.asLong());
        return network != null && network.valid ? network : null;
    }

    // ---------------------------------------------------------------- per-tick work budget

    /** Where next tick's loop starts. Pipes that didn't get a turn because the budget ran out go first. */
    private int extractorCursor;
    private boolean outOfBudget;
    private int tickCalls;
    private int callBudget;
    /** Read from the config once per tick. */
    private int maxCounted;
    /** Read from the config once per tick (step 38). */
    private int maxEmptyWait;
    /** Read from the config once per tick (decision 2, review R6). */
    private int blockedWait;
    /** Step 39: time spent re-sorting destinations this tick, and its limit (a quarter of the tick's time limit). */
    private long resortNanos;
    private long resortBudget;
    private long tickStartNanos;
    private long nanoBudget;
    /** Step P63: the server config's group_vanilla_moves, read once per tick. */
    private boolean groupingAllowed;

    // Stats over the current one-second window, published every 20 ticks for /daisychain stats.
    private int windowTicks;
    private long windowCalls;
    private long windowMaxNanos;
    private long windowTotalNanos;
    private int windowBudgetHits;
    private int windowMaxWaiting;
    private long lastSecondCalls;
    private long lastSecondMaxNanos;
    private long lastSecondTotalNanos;
    private int lastSecondBudgetHits;
    private int lastSecondMaxWaiting;

    // Step 37: peaks since the last /daisychain stats, to catch one-off costs such as rebuilding a big network after a
    // pipe is broken or placed (they would be missed by the one-second window if stats is run a few seconds later).
    private long peakTickNanos;
    private int peakBuilds;
    private long peakBuildNanos;
    private int peakBinds;
    private long peakBindNanos;
    /** Step 113: items moved, pipe time and ticks since the last resetPeaks(), for the cost per 1,000 items. */
    private long peakItemsMoved;
    private long peakTotalNanos;
    private int peakTicks;

    /**
     * Runs once per server tick for this dimension. Only pulling pipes with a side that is due do any work.
     * All pipes share one budget per tick (inventory calls and time). When it runs out, the rest wait one tick
     * and go first next time, so every pipe still gets its turn, just slower.
     */
    public void tick() {
        if (pasted != null) {
            endPaste(); // only after a paste that failed halfway: its pulls must still wake
        }
        // Step P55: a backstop. Every transfer closes what a handler left open, but if a transaction is still open after
        // the pipes' tick (and wasn't before), it is closed here so the rest of the server tick isn't jammed.
        boolean clearBefore = Transaction.getLifecycle() == Transaction.Lifecycle.NONE;
        MoveBatch.mayCloseStale = clearBefore; // step P56
        try {
            tickNetworks();
        } finally {
            MoveBatch.flushGroup(); // step P59: nothing shared stays open past the pipes' tick, even if it threw
            MoveBatch.mayCloseStale = false;
            if (clearBefore && Transaction.getLifecycle() != Transaction.Lifecycle.NONE) {
                TransactionLeaks.closeLeaks(-1);
                TransactionLeaks.countAfterTick();
                HandlerFailures.leftOverAfterTick();
            }
        }
    }

    private void tickNetworks() {
        if (!ticketCrossings.isEmpty()) {
            settleTicketCrossings(); // review R17: before any pipe moves anything this tick
        }
        if (!releasedCaps.isEmpty() && level.getGameTime() % CAPS_KEEP_TICKS == 0) {
            sweepTargetCaps(level.getGameTime()); // step 119
        }
        if (!unknownRedstone.isEmpty() && level.getGameTime() % SIGNAL_RETRY_TICKS == 0) {
            retryUnknownRedstone(); // review R5: from here, never from inside a chunk event (it reads the world)
        }
        if (extractors.isEmpty()) {
            recordTick(0, 0L, false, 0);
            return;
        }
        tickStartNanos = System.nanoTime();
        long now = level.getGameTime();
        int maxSlots = DaisychainConfig.MAX_SOURCE_SLOTS_SCANNED.getAsInt();
        int maxCalls = DaisychainConfig.MAX_HANDLER_CALLS_PER_TRANSFER.getAsInt();
        int maxBackoff = DaisychainConfig.MAX_IDLE_BACKOFF.getAsInt();
        maxCounted = DaisychainConfig.MAX_SLOTS_COUNTED.getAsInt();
        maxEmptyWait = DaisychainConfig.MAX_EMPTY_WAIT_TICKS.getAsInt();
        blockedWait = DaisychainConfig.BLOCKED_WAIT_TICKS.getAsInt();
        callBudget = DaisychainConfig.MAX_HANDLER_CALLS_PER_TICK.getAsInt();
        nanoBudget = (long) (DaisychainConfig.MAX_MILLISECONDS_PER_TICK.getAsDouble() * 1_000_000.0);
        groupingAllowed = DaisychainConfig.GROUP_VANILLA_MOVES.getAsBoolean();
        tickCalls = 0;
        outOfBudget = false;
        // Step P61: a shared root's commit lands where it is flushed; keep it small when the time limit is small.
        MoveBatch.MOVES.now = now;
        MoveBatch.MOVES.groupCap = (int) Math.max(8, Math.min(MoveBatch.MAX_GROUP_MOVES, nanoBudget / 40_000L));
        resortNanos = 0;
        resortBudget = nanoBudget / 4;

        int size = extractors.size();
        int first = extractorCursor < size ? extractorCursor : 0;
        int waiting = 0;
        for (int n = 0; n < size; n++) {
            int i = first + n;
            if (i >= size) {
                i -= size;
            }
            if (i >= extractors.size()) {
                continue; // review: a transfer this tick removed a pulling pipe, so the list is shorter than it was
            }
            Extractor extractor = extractors.get(i);
            if (now < extractor.nextRun) {
                continue;
            }
            if (!outOfBudget && budgetSpent()) {
                outOfBudget = true;
                MoveBatch.flushGroup(); // step P59: what is shared is committed within this tick's time
            }
            if (outOfBudget) {
                if (waiting == 0) {
                    extractorCursor = i; // first pipe that didn't get its turn goes first next tick
                }
                waiting++;
                if (lagProbe != null) {
                    lagProbe.waited(extractor); // step 116
                }
                continue; // keep counting for stats; nothing else is done
            }
            runExtractor(extractor, now, maxSlots, maxCalls, maxBackoff);
            if (outOfBudget && waiting == 0) {
                // Ran out partway through this pipe: its remaining sides go first next tick.
                extractorCursor = i;
                waiting++;
            }
        }
        MoveBatch.flushGroup(); // step P59: inside the timed part, so the tick's time includes it
        recordTick(tickCalls, System.nanoTime() - tickStartNanos, outOfBudget, waiting);
    }

    private boolean budgetSpent() {
        return tickCalls >= callBudget || System.nanoTime() - tickStartNanos >= nanoBudget;
    }

    private void recordTick(int calls, long nanos, boolean hitBudget, int waiting) {
        peakTotalNanos += nanos;
        peakTicks++;
        if (nanos > peakTickNanos) {
            peakTickNanos = nanos;
        }
        windowCalls += calls;
        windowTotalNanos += nanos;
        if (nanos > windowMaxNanos) {
            windowMaxNanos = nanos;
        }
        if (hitBudget) {
            windowBudgetHits++;
        }
        if (waiting > windowMaxWaiting) {
            windowMaxWaiting = waiting;
        }
        if (++windowTicks >= 20) {
            lastSecondCalls = windowCalls;
            lastSecondMaxNanos = windowMaxNanos;
            lastSecondTotalNanos = windowTotalNanos;
            lastSecondBudgetHits = windowBudgetHits;
            lastSecondMaxWaiting = windowMaxWaiting;
            windowTicks = 0;
            windowCalls = 0;
            windowMaxNanos = 0;
            windowTotalNanos = 0;
            windowBudgetHits = 0;
            windowMaxWaiting = 0;
        }
        LagProbe probe = lagProbe;
        if (probe != null && probe.recordTick(nanos, hitBudget, waiting)) {
            lagProbe = null; // step 116: time is up; report once, after this tick's pipe work
            probe.finish(level, this);
        }
    }

    /** Average time per tick spent on pipe transfers in this dimension during the last full second, in nanoseconds. */
    public long lastSecondAverageNanos() {
        return lastSecondTotalNanos / 20;
    }

    /** Inventory calls made by all pulling pipes in this dimension during the last full second. */
    public long lastSecondCalls() {
        return lastSecondCalls;
    }

    /** Longest single tick of item transfers during the last full second, in nanoseconds. */
    public long lastSecondMaxNanos() {
        return lastSecondMaxNanos;
    }

    /** Slowest tick of pipe work since the last resetPeaks(), in nanoseconds. */
    public long peakTickNanos() {
        return peakTickNanos;
    }

    /** Networks built (or rebuilt) since the last resetPeaks(). */
    public int peakBuilds() {
        return peakBuilds;
    }

    /** Slowest single network build since the last resetPeaks(), in nanoseconds. */
    public long peakBuildNanos() {
        return peakBuildNanos;
    }

    /** Times a pulling pipe re-sorted its destinations (after its network was rebuilt) since the last resetPeaks(). */
    public int peakBinds() {
        return peakBinds;
    }

    /** Total time spent re-sorting destinations since the last resetPeaks(), in nanoseconds. */
    public long peakBindNanos() {
        return peakBindNanos;
    }

    /** Starts a new peak window (called by /daisychain stats after showing the peaks). */
    public void resetPeaks() {
        peakTickNanos = 0;
        peakBuilds = 0;
        peakBuildNanos = 0;
        peakBinds = 0;
        peakBindNanos = 0;
        peakItemsMoved = 0;
        peakTotalNanos = 0;
        peakTicks = 0;
    }

    /** Step 113: items moved by pulling pipes since the last resetPeaks(). */
    public long peakItemsMoved() {
        return peakItemsMoved;
    }

    /** Step 113: time spent on all pipe work (items, fluids, energy) since the last resetPeaks(), in nanoseconds. */
    public long peakTotalNanos() {
        return peakTotalNanos;
    }

    /** Step 113: ticks counted since the last resetPeaks(). */
    public int peakTicks() {
        return peakTicks;
    }

    /** Ticks (out of 20) in the last full second where the budget ran out. */
    public int lastSecondBudgetHits() {
        return lastSecondBudgetHits;
    }

    /**
     * The channels of a side changed (present: one bit per channel left). It can lose its last blocked channel or be an
     * ordinary side again, so its waiting time starts over, and only its own: the network wakes, but other sides keep
     * theirs. A deleted channel's notices go with it.
     */
    public void channelsChanged(BlockPos pos, Direction side, int present) {
        Extractor extractor = extractorsByPos.get(pos.asLong());
        if (extractor != null) {
            int i = side.get3DDataValue();
            extractor.stuckSince[i] = 0;
            if (extractor.schedules != null && extractor.schedules[i] != null) {
                extractor.schedules[i].keepNotices(present);
            }
            if ((present & 1) == 0) {
                for (int r = 0; r < PipeKind.RESOURCE_COUNT; r++) {
                    int bit = Extractor.statusBit(r, i);
                    extractor.keepPausedMask &= ~bit;
                    extractor.fillPausedMask &= ~bit;
                }
            }
        }
    }

    /** Step 198: remembers since when a side has had something to send that went nowhere (for /daisychain stuck). */
    private static void noteStuck(Extractor extractor, int side, boolean stuck, long now) {
        if (!stuck) {
            extractor.stuckSince[side] = 0;
        } else if (extractor.stuckSince[side] == 0) {
            extractor.stuckSince[side] = Math.max(1, now);
        }
    }

    /** Step 200: Jade's "Last 10 s" window. */
    public static final int MOVED_WINDOW = 200;

    /** Step 200: adds what a side moved to the current window, rolling the windows when one is over. */
    private static void noteMoved(Extractor extractor, int slot, int amount, long now) {
        if (extractor.movedWindowStart == Long.MIN_VALUE) {
            extractor.movedWindowStart = now; // the first window starts with the side's first run
        }
        long age = now - extractor.movedWindowStart;
        if (age >= MOVED_WINDOW) {
            if (age >= 2L * MOVED_WINDOW) {
                java.util.Arrays.fill(extractor.movedLastWindow, 0L); // nothing ran during the whole last window
            } else {
                System.arraycopy(extractor.movedWindow, 0, extractor.movedLastWindow, 0, extractor.movedWindow.length);
            }
            java.util.Arrays.fill(extractor.movedWindow, 0L);
            extractor.movedWindowStart = now;
        }
        if (amount > 0) {
            extractor.movedWindow[slot] += amount;
        }
    }

    /**
     * Step 200: what the pull side at pos moved of a resource in the last full window (MOVED_WINDOW ticks), or -1 if it
     * isn't a pull side. A side that stopped running counts as having moved nothing.
     */
    public long recentlyMoved(BlockPos pos, Direction side, int resource) {
        Extractor extractor = extractorsByPos.get(pos.asLong());
        if (extractor == null) {
            return -1;
        }
        int slot = resource * 6 + side.get3DDataValue();
        if (extractor.movedWindowStart == Long.MIN_VALUE) {
            return 0; // hasn't run yet
        }
        long age = level.getGameTime() - extractor.movedWindowStart;
        if (age >= 2L * MOVED_WINDOW) {
            return 0;
        }
        return age >= MOVED_WINDOW ? extractor.movedWindow[slot] : extractor.movedLastWindow[slot];
    }

    /** Step 198: a pull side that has been stuck since a given game time. */
    public record StuckSide(BlockPos pos, Direction side, long since, int status) {
    }

    /**
     * Step 198: pull sides in this dimension stuck for at least minTicks (something to send that nothing takes, or no
     * destinations), longest first. Only when asked (the command), never per tick.
     */
    public List<StuckSide> stuckSides(long minTicks) {
        long now = level.getGameTime();
        List<StuckSide> out = new java.util.ArrayList<>();
        for (int i = 0; i < extractors.size(); i++) {
            Extractor extractor = extractors.get(i);
            for (int side = 0; side < 6; side++) {
                long since = extractor.stuckSince[side];
                if (since > 0 && now - since >= minTicks && (extractor.extractMask & (1 << side)) != 0) {
                    int status = SideStatus.STARTING;
                    for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
                        status = SideStatus.better(status, extractor.sideStatus[resource * 6 + side]);
                    }
                    Direction direction = Direction.from3DDataValue(side);
                    if (status == SideStatus.NO_DESTINATION && !sourceHasOffer(extractor, direction, side)) {
                        continue; // empty source with no destinations isn't stuck
                    }
                    out.add(new StuckSide(extractor.pos, direction, since, status));
                }
            }
        }
        out.sort(java.util.Comparator.comparingLong(StuckSide::since));
        return out;
    }

    /**
     * Only called by /daisychain stuck for NO_DESTINATION candidates: checks whether the adjacent block actually has
     * anything matching an active unmatched resource/channel, so empty sources aren't reported as stuck. Never loads
     * chunks and never runs per tick.
     */
    private boolean sourceHasOffer(Extractor extractor, Direction direction, int side) {
        if (!Loaded.isLoaded(level, extractor.pos.relative(direction))) {
            return false;
        }
        PipeDataBlockEntity data = extractor.data;
        if (data == null) {
            return false;
        }
        int maxSlots = DaisychainConfig.MAX_SLOTS_COUNTED.getAsInt();
        ChannelFace face = data.channels(direction);
        if (face != null) {
            ChannelSchedule schedule = extractor.schedules == null ? null : extractor.schedules[side];
            if (face.paused() || schedule == null) {
                return false;
            }
            for (int r = 0; r < PipeKind.RESOURCE_COUNT; r++) {
                if (!extractor.kind.carries(r)) {
                    continue;
                }
                for (int c = 0; c < ChannelFace.LIMIT; c++) {
                    if (face.allows(c, r, false)
                            && schedule.status[r * ChannelFace.LIMIT + c] == SideStatus.NO_MATCHING_INSERT) {
                        var rule = face.rule(c);
                        if (hasResourceOffer(extractor, direction, r, rule.activeFilter(direction, r),
                                rule.filterDenies(direction, r), maxSlots)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
        for (int r = 0; r < PipeKind.RESOURCE_COUNT; r++) {
            if (extractor.kind.carries(r) && data.pullsResource(direction, r)
                    && extractor.sideStatus[r * 6 + side] == SideStatus.NO_DESTINATION
                    && hasResourceOffer(extractor, direction, r, data.activeFilter(direction, r),
                            data.filterDenies(direction, r), maxSlots)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasResourceOffer(Extractor extractor, Direction direction, int resource,
                                     @Nullable com.daisychain.filter.ItemFilter filter, boolean deny, int maxSlots) {
        try {
            if (resource == PipeKind.ITEMS) {
                var src = extractor.source(level, direction);
                if (src == null) {
                    return false;
                }
                int slots = Math.min(src.size(), maxSlots);
                for (int s = 0; s < slots; s++) {
                    var res = src.getResource(s);
                    if (!res.isEmpty() && src.getAmountAsLong(s) > 0
                            && (filter == null || filter.test(res.toStack(1), deny))) {
                        return true;
                    }
                }
                return false;
            }
            if (resource == PipeKind.FLUIDS) {
                var src = extractor.fluidSource(level, direction);
                if (src == null) {
                    return false;
                }
                int tanks = Math.min(src.size(), maxSlots);
                for (int t = 0; t < tanks; t++) {
                    var res = src.getResource(t);
                    int amount = src.getAmountAsInt(t);
                    if (!res.isEmpty() && amount > 0
                            && (filter == null || filter.testFluid(res.toStack(amount), deny))) {
                        return true;
                    }
                }
                return false;
            }
            if (resource == PipeKind.ENERGY_RES) {
                var src = extractor.energySource(level, direction);
                return src != null && src.getAmountAsLong() > 0;
            }
            if (resource == PipeKind.CHEMICALS && DaisychainConfig.CHEMICALS_ENABLED.getAsBoolean()) {
                var ops = com.daisychain.compat.Chemicals.ops();
                Object src = ops == null ? null : extractor.chemicalSource(level, direction);
                return src != null && hasChemicalOffer(ops, src, filter, deny, maxSlots);
            }
        } catch (LinkageError | RuntimeException e) {
            return false;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static <H, S> boolean hasChemicalOffer(com.daisychain.compat.ChemicalOps<H, S> ops, Object rawSrc,
                                                   @Nullable com.daisychain.filter.ItemFilter filter, boolean deny,
                                                   int maxSlots) {
        H src = (H) rawSrc;
        int tanks = Math.min(ops.tanks(src), maxSlots);
        for (int t = 0; t < tanks; t++) {
            S stack = ops.inTank(src, t);
            if (!ops.isEmpty(stack) && (filter == null || filter.testChemical(ops, ops.chemical(stack), deny))) {
                return true;
            }
        }
        return false;
    }

    /** Most pulling pipes left waiting for the next tick, during the last full second. */
    public int lastSecondMaxWaiting() {
        return lastSecondMaxWaiting;
    }

    /**
     * One transfer of one resource from one pull side, with that resource's settings. Returns the amount moved (items,
     * mB or FE); extractor.calls holds the handler calls it made.
     */
    private int transfer(Extractor extractor, Direction direction, int resource, int tier, PipeDataBlockEntity data,
                         int maxSlots, int maxCalls) {
        extractor.busy = true; // step 109: a push into this pipe from inside this transfer is refused
        MoveBatch batch = MoveBatch.MOVES;
        batch.off = extractor.batchOffUntil > level.getGameTime(); // step P10: after a batch commit threw
        batch.undoneWhole = false;
        // Step P61: only item moves between trusted handlers can share a root across transfers, and not while
        // /daisychain lag times each transfer by itself. Step P63: nor when the server config turns sharing off.
        batch.startTransfer(groupingAllowed && resource == PipeKind.ITEMS && lagProbe == null && !extractor.groupingOff,
                resource != PipeKind.ITEMS);
        int moved = 0;
        try {
            LagProbe probe = lagProbe;
            if (probe == null) {
                moved = transferNow(extractor, direction, resource, tier, data, maxSlots, maxCalls);
            } else {
                // Step 116: /daisychain lag is running: time and count this transfer for its pull side.
                long start = System.nanoTime();
                moved = transferNow(extractor, direction, resource, tier, data, maxSlots, maxCalls);
                // Step P38: the batch commit (chests marking themselves changed, cauldrons sending block updates) is part
                // of this side's cost, so it is timed too. The finish in finally then has nothing left to do.
                finishBatch(batch, extractor, direction);
                probe.transferDone(extractor, direction.get3DDataValue(), resource, System.nanoTime() - start,
                        extractor.calls, batch.undoneWhole ? 0 : moved);
            }
        } catch (RuntimeException e) {
            // Step 185: a handler threw where the transfer couldn't catch it itself (the source, most likely; nothing
            // had been taken out then). This side's run ends; the server tick goes on.
            if (!batch.leakPending()) { // step P55: a leak is reported by finishBatch instead
                HandlerFailures.side(extractor, direction, e);
            }
            moved = batch.keptMoved; // earlier moves already kept in root will still commit in finishBatch
            if (moved > 0) {
                if (resource == PipeKind.ENERGY_RES) {
                    extractor.addEnergyUsed(direction.get3DDataValue(), moved);
                } else if (resource == PipeKind.ITEMS) {
                    peakItemsMoved += moved;
                }
            }
        } finally {
            // Step P10: the moves of this transfer become final here (a move a throw left open is rolled back).
            try {
                finishBatch(batch, extractor, direction);
            } finally {
                extractor.clearTransferCaches(); // release handler references even when a transfer throws
                extractor.busy = false; // step P56: even if finishing threw
            }
        }
        if (batch.groupMoves >= batch.groupCap) {
            MoveBatch.flushGroup(); // step P61: a shared root holds at most groupCap moves
        }
        // Step P56: a batch rolled back whole for a leak moved nothing, whatever the moves counted.
        if (batch.undoneWhole) {
            extractor.undoneBatches++;
            if (resource == PipeKind.ENERGY_RES) {
                extractor.refundEnergyUsed(direction.get3DDataValue(), moved); // step P57: charged in transferNow
            }
            return 0;
        }
        return moved;
    }

    /** Step P10: commits the transfer's batch of moves. Safe to call twice (the second call finds nothing open). */
    private void finishBatch(MoveBatch batch, Extractor extractor, Direction direction) {
        RuntimeException commitError = batch.finish();
        // Step P61: the shared group root may stay open after a transfer; only something else open counts.
        boolean stillOpen = MoveBatch.mayCloseStale && batch.somethingLeftOpen();
        if (stillOpen || batch.staleClosed) {
            // Step P56: one thread-local read per transfer. A transaction is still open after this transfer (a block's
            // commit callback, or a handler called outside a move, opened it and never closed it), or one was found
            // open before a move: closed, so the next transfer isn't jammed. Step P57: the side stays batched (move
            // by move can't name this kind of block either, and would only pay more for it).
            batch.staleClosed = false;
            if (stillOpen) {
                batch.closeLeftOpen();
                TransactionLeaks.countAfterTransfer();
            }
            HandlerFailures.leftOverAfterTransfer(extractor, direction);
        }
        if (batch.sourceLeaked) {
            // Step P58: the source left a transaction open (what it touched is rolled back): the side stops a long while.
            batch.sourceLeaked = false;
            HandlerFailures.sourceLeaked(level, extractor, direction);
        } else if (commitError instanceof MoveBatch.Leaked) {
            // Step P55: rolled back whole; the side commits move by move for a while, which names the block.
            extractor.batchOffUntil = level.getGameTime() + HandlerFailures.QUARANTINE_TICKS;
            HandlerFailures.leak(extractor, direction, commitError);
        } else if (commitError != null) {
            // Some block's commit threw; which one isn't known here. The moves are applied (counted). This side
            // commits each move by itself for a while, which names the block and leaves only it alone.
            extractor.batchOffUntil = level.getGameTime() + HandlerFailures.QUARANTINE_TICKS;
            HandlerFailures.batchCommit(extractor, direction, commitError);
        }
    }

    private int transferNow(Extractor extractor, Direction direction, int resource, int tier, PipeDataBlockEntity data,
                            int maxSlots, int maxCalls) {
        if (resource == PipeKind.CHEMICALS) {
            // Step 172: gas pipes (Mekanism chemicals); the server config can switch them off.
            if (!DaisychainConfig.CHEMICALS_ENABLED.getAsBoolean()) {
                return 0;
            }
            return ChemicalTransfer.transfer(level, extractor, direction, extractor.destinations,
                    data.distribution(direction), data.allowsSelfFeed(direction),
                    data.activeFilter(direction, resource), data.filterDenies(direction, resource),
                    Math.min(extractor.remaining,UpgradeSpeeds.chemicalMb(tier)), data.batch(direction, resource),
                    data.keepInSource(direction, resource), data.fillDestinationTo(direction, resource),
                    maxCounted, maxSlots, maxCalls);
        }
        if (resource == PipeKind.FLUIDS) {
            return FluidTransfer.transfer(level, extractor, direction, extractor.destinations,
                    data.distribution(direction), data.allowsSelfFeed(direction),
                    data.activeFilter(direction, resource), data.filterDenies(direction, resource),
                    Math.min(extractor.remaining,UpgradeSpeeds.fluidMb(tier)), data.batch(direction, resource),
                    data.keepInSource(direction, resource), data.fillDestinationTo(direction, resource),
                    maxCounted, maxSlots, maxCalls);
        }
        if (resource == PipeKind.ENERGY_RES) {
            // Step 109: what this side pulls and what blocks push into it share the side's speed.
            int side = direction.get3DDataValue();
            int perTransfer = UpgradeSpeeds.energyFe(tier);
            int batch = data.batch(direction, resource);
            if (batch > 0 && extractor.data.channels(direction) == null) {
                perTransfer = Math.min(perTransfer, batch);
            }
            int allowance = extractor.energyAllowance(side, level.getGameTime(),
                    extractor.data.channels(direction) == null ? resourceInterval(data, direction, resource, tier)
                            : UpgradeSpeeds.energyInterval(tier), perTransfer);
            int moved = EnergyTransfer.transfer(level, extractor, direction, extractor.destinations,
                    data.allowsSelfFeed(direction),
                    allowance, data.batch(direction, resource),
                    data.keepInSource(direction, resource), data.fillDestinationTo(direction, resource), maxCalls);
            extractor.addEnergyUsed(side, moved);
            return moved;
        }
        int movedItems = ItemTransfer.transfer(level, extractor, direction, extractor.destinations,
                data.distribution(direction), data.allowsSelfFeed(direction),
                data.activeFilter(direction, resource), data.filterDenies(direction, resource),
                Math.min(extractor.remaining,UpgradeSpeeds.items(tier)), data.batch(direction, resource),
                data.keepInSource(direction, resource), data.fillDestinationTo(direction, resource),
                maxCounted, maxSlots, maxCalls);
        peakItemsMoved += movedItems;
        return movedItems;
    }

    /**
     * Runs every pull side of one pipe that is due and that its redstone setting allows. Each side uses its own
     * upgrade's speed and keeps its own schedule; afterwards extractor.nextRun is set to the earliest side.
     * If the tick budget runs out partway, the remaining due sides stay due and are tried first next tick.
     */
    private void runExtractor(Extractor extractor, long now, int maxSlots, int maxCalls, int maxBackoff) {
        if (!level.shouldTickBlocksAt(extractor.chunkKey)) {
            // Decision 1 (zerobit, 2026-11-09; review R9): pipes work where machines work. The game only ticks hoppers,
            // furnaces and machines in chunks inside the simulation distance (or kept ticking by a chunk loader), and
            // this is the very check it uses for them (Level.tickBlockEntities). A pulling pipe in a chunk that is only
            // loaded for viewing does nothing and looks again in a second. One map lookup per run.
            extractor.nextRun = now + NOT_TICKING_RETRY_TICKS;
            return;
        }
        PipeDataBlockEntity data = extractor.data;
        // Step 36: the pipe's block state and network are remembered between runs, and only looked up again when the
        // pipe changes (onPipeChanged / setExtractor clear cachedState) or the network was invalidated. Saves a chunk
        // lookup and a hash map lookup per run.
        BlockState state = extractor.cachedState;
        PipeNetwork network = extractor.sortedFor;
        if (state == null || network == null || !network.valid) {
            state = level.getBlockState(extractor.pos);
            MoveBatch.flushGroup(); // step P59: a rebuild asks blocks for their capabilities (other mods' code)
            network = data != null && state.getBlock() instanceof BasePipeBlock ? getOrBuild(extractor.pos) : null;
            extractor.cachedState = network != null ? state : null;
        }
        if (network == null || data == null) {
            // Not ready (block entity missing or network unavailable): look again after the normal interval.
            extractor.nextRun = now + UpgradeSpeeds.interval(extractor.kind, 0);
            return;
        }
        if (extractor.sortedFor != network || extractor.needsResort) {
            if (resortNanos >= resortBudget) {
                // Step 39: re-sorting gets at most a quarter of the tick's time limit, so after a change in a huge
                // network only that network's pipes wait (a few more ticks); every other network keeps running.
                extractor.nextRun = now + 1;
                return;
            }
            // Only after a rebuild, so timing it here costs nothing in normal running.
            MoveBatch.flushGroup(); // step P59: binding reads the destinations' capabilities
            long bindStart = System.nanoTime();
            extractor.bindTo(network);
            long bindTime = System.nanoTime() - bindStart;
            resortNanos += bindTime;
            peakBinds++;
            peakBindNanos += bindTime;
        }
        if (!extractor.poweredKnown && signalReadable(extractor.pos)) {
            MoveBatch.flushGroup(); // step P61: reading the signal runs the neighbours' own code
            extractor.lastPowered = level.hasNeighborSignal(extractor.pos);
            extractor.poweredKnown = true;
        }
        boolean powered = extractor.lastPowered;

        long next = Long.MAX_VALUE;
        int firstSide = extractor.sideCursor;
        boolean cursorMoved = false;
        for (int k = 0; k < 6; k++) {
            int side = firstSide + k;
            if (side >= 6) {
                side -= 6;
            }
            Direction direction = Direction.from3DDataValue(side);
            int bit = 1 << side;
            if ((extractor.extractMask & bit) == 0
                    || state.getValue(BasePipeBlock.propertyFor(direction)) != SideState.EXTRACT) {
                extractor.sideNextRun[side] = 0;
                extractor.stuckSince[side] = 0; // step 204: not pulling, so not stuck either
                continue;
            }
            long heldUntil = extractor.sideHeldUntil[side];
            if (heldUntil != 0) {
                // Step P58: the block it pulls from left a transaction open: left alone (HandlerFailures.LEAK_HOLD_TICKS)
                // until then, or until another block takes its place (looked at only after a change was signalled).
                if (now < heldUntil) {
                    boolean recheck = (extractor.holdRecheck & bit) != 0;
                    if (!recheck || !extractor.sourceReplaced(level, side)) {
                        // A look that couldn't happen yet (its block's chunk isn't loaded) is tried again a second later.
                        next = Math.min(next, recheck ? now + 20 : heldUntil);
                        continue;
                    }
                }
                extractor.endHold(side);
            }
            if (now < extractor.sideNextRun[side]) {
                next = Math.min(next, extractor.sideNextRun[side]);
                continue;
            }
            ChannelFace face = data.channels(direction);
            if (face != null) {
                boolean woken = extractor.sideNextRun[side] == 0;
                int callsBefore = tickCalls;
                long due = runChannels(extractor,face,now,maxSlots,maxCalls,maxBackoff);
                if (extractor.index < 0) {
                    return; // the pipe was removed during its own transfer, as below
                }
                if (woken && outOfBudget && due != Long.MAX_VALUE) {
                    due = 0; // still counts as woken: it gets its place in the interval on the run that really happens
                } else if (woken && tickCalls != callsBefore && due != Long.MAX_VALUE && due > now + 1) {
                    // Spread over the interval, as ordinary sides are below. Not when every channel was only cooling
                    // down: that would hold up its next send.
                    due += Math.floorMod(HashCommon.mix(extractor.pos.asLong() + side),
                            (int) Math.min(due - now, MAX_SPREAD_TICKS));
                }
                extractor.sideNextRun[side] = due;
                next = Math.min(next,due);
                if (outOfBudget && !cursorMoved) {
                    extractor.sideCursor = side;
                    cursorMoved = true;
                }
                continue;
            }
            RedstoneMode mode = data.redstoneMode(direction);
            boolean active = switch (mode) {
                case ALWAYS -> true;
                case ON_WITH_SIGNAL -> powered;
                case OFF_WITH_SIGNAL -> !powered;
                case PULSE -> (extractor.pendingPulse & bit) != 0;
            };
            if (!extractor.poweredKnown && (mode == RedstoneMode.ON_WITH_SIGNAL || mode == RedstoneMode.OFF_WITH_SIGNAL)) {
                // Review R5: part of the area around the pipe isn't loaded, so the signal can't be read yet. Don't
                // guess "no signal" (that left "On with signal" sides asleep for good and let "Off with signal" sides
                // run): look again in a second. Costs one loaded check per second for the few pipes this affects.
                long retry = now + SIGNAL_RETRY_TICKS;
                extractor.sideNextRun[side] = retry;
                next = Math.min(next, retry);
                extractor.setStatus(side, SideStatus.STARTING);
                extractor.stuckSince[side] = 0; // step 204: waiting for the signal, not for room
                continue;
            }
            if (!active) {
                // Can't run until the redstone signal changes: sleep (costs nothing until then).
                extractor.sideNextRun[side] = Long.MAX_VALUE;
                extractor.setStatus(side, mode == RedstoneMode.PULSE ? SideStatus.WAITING_FOR_PULSE
                        : SideStatus.REDSTONE_OFF);
                extractor.stuckSince[side] = 0; // step 204: switched off by redstone, so not stuck
                continue;
            }
            if (!outOfBudget && budgetSpent()) {
                outOfBudget = true;
                MoveBatch.flushGroup(); // step P59
            }
            if (outOfBudget) {
                // Out of budget for this tick: stay due, and this side goes first next tick.
                if (!cursorMoved) {
                    extractor.sideCursor = side;
                    cursorMoved = true;
                    if (lagProbe != null) {
                        lagProbe.waited(extractor); // step 116
                    }
                }
                next = Math.min(next, extractor.sideNextRun[side]);
                continue;
            }
            int tier = extractor.speedTier(data, direction);
            int interval = sideInterval(extractor, data, direction, tier);
            // Wakes cancel idle retries, but a successful send still owns its full interval.
            if (extractor.kind != PipeKind.UNIVERSAL) {
                long due = extractor.resourceLastRun[extractor.kind.resource() * 6 + side] + interval;
                if (now < due) {
                    extractor.sideNextRun[side] = due;
                    next = Math.min(next, due);
                    continue;
                }
            }
            extractor.pendingPulse &= ~bit; // step 123: Send every
            boolean wasWoken = extractor.sideNextRun[side] == 0;
            extractor.sawItems = false;
            extractor.sideLastRun[side] = now;
            int moved = 0;
            int calls = 0;
            boolean itemsBlocked = false; // decision 2: this run had items to send and every destination refused them
            boolean noDestination = extractor.destinations.isEmpty();
            if (extractor.kind == PipeKind.UNIVERSAL) {
                // Universal pipe (step 33): items, fluids, energy and (step 176) chemicals, each at its own speed. The
                // side wakes as often as its fastest resource; a resource only runs once its own interval has passed.
                boolean saw = false;
                for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
                    if (extractor.sideHeldUntil[side] > now) {
                        break; // step P58: the block left a transaction open just now: nothing more is asked of it
                    }
                    int slot = resource * 6 + side;
                    if (!extractor.kind.carries(resource) // step 170: only what this pipe carries
                            || !data.pullsResource(direction, resource) || now < extractor.resourceLastRun[slot]
                            + resourceInterval(data, direction, resource, tier)) {
                        continue; // switched off on this side (step 33a), or not due yet
                    }
                    extractor.resourceLastRun[slot] = now;
                    extractor.sawItems = false;
                    int movedNow = transfer(extractor, direction, resource, tier, data, maxSlots, maxCalls);
                    calls += extractor.calls;
                    extractor.sideStatus[slot] = (byte) status(movedNow, noDestination, extractor.sawItems);
                    noteMoved(extractor, slot, movedNow, now);
                    saw |= extractor.sawItems;
                    moved += movedNow;
                    itemsBlocked |= resource == PipeKind.ITEMS && movedNow == 0 && extractor.sawItems;
                }
                extractor.sawItems = saw; // any resource had something to give (backoff below)
                int best = SideStatus.STARTING;
                for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
                    if (extractor.kind.carries(resource) && data.pullsResource(direction, resource)) {
                        best = SideStatus.better(best, extractor.sideStatus[resource * 6 + side]);
                    }
                }
                noteStuck(extractor, side, best == SideStatus.WAITING || best == SideStatus.NO_DESTINATION, now);
            } else if (data.pullsResource(direction, extractor.kind.resource())) {
                moved = transfer(extractor, direction, extractor.kind.resource(), tier, data, maxSlots, maxCalls);
                if (moved > 0) {
                    extractor.resourceLastRun[extractor.kind.resource() * 6 + side] = now;
                }
                calls = extractor.calls;
                itemsBlocked = extractor.kind.resource() == PipeKind.ITEMS && moved == 0 && extractor.sawItems;
                extractor.sideStatus[extractor.kind.resource() * 6 + side] =
                        (byte) status(moved, noDestination, extractor.sawItems);
                noteMoved(extractor, extractor.kind.resource() * 6 + side, moved, now);
                noteStuck(extractor, side, moved == 0 && (extractor.sawItems || noDestination), now);
            } else {
                extractor.stuckSince[side] = 0; // step 204: this side's pulling is switched off
            }
            tickCalls += Math.max(1, calls);
            if (extractor.index < 0) {
                return; // the pipe was removed during its own transfer: nothing more to run or to schedule
            }
            if (moved == 0 && !extractor.sawItems && Loaded.isLoaded(level, extractor.pos.relative(direction))
                    && !extractor.hasAnySource(level, direction)) {
                // Nothing next to this pull side to pull from (step 34: pull sides no longer need a block there):
                // sleep at zero cost until a neighbor or its capability changes (Extractor.wakeIdleSides).
                extractor.idleMask |= bit;
                extractor.sideNextRun[side] = Long.MAX_VALUE;
                extractor.setStatus(side, SideStatus.NO_SOURCE);
                extractor.stuckSince[side] = 0; // nothing to pull from, so not stuck (it won't run again to clear this)
                continue;
            }
            extractor.idleMask &= ~bit;
            if (moved > 0) {
                extractor.sideBackoff[side] = 1;
            } else {
                extractor.sideBackoff[side] = retryFactor(extractor.sideBackoff[side], interval, maxBackoff,
                        extractor.sawItems, itemsBlocked);
            }
            // Spread pipes over the interval so they don't all run on the same tick. Step 123: over at most 20 ticks,
            // so a side set to send every 2 minutes doesn't wait up to 2 more after being woken.
            long offset = wasWoken ? Math.floorMod(HashCommon.mix(extractor.pos.asLong() + side),
                    Math.min(interval, MAX_SPREAD_TICKS)) : 0;
            long sideNext = now + (long) interval * extractor.sideBackoff[side] + offset;
            extractor.sideNextRun[side] = sideNext;
            next = Math.min(next, sideNext);
        }
        if (!cursorMoved) {
            extractor.sideCursor = 0;
        }
        extractor.nextRun = next;
    }

    // Empty sources must be checked within the configured wait (or the normal interval).
    // Full item storages are expensive to scan. Back off to at least blockedWait between retries.
    private int retryFactor(int previous, int interval, int maxBackoff, boolean sawItems, boolean itemsBlocked) {
        int cap = !sawItems ? Math.max(1, maxEmptyWait / interval)
                : itemsBlocked ? Math.max(maxBackoff, Math.ceilDiv(blockedWait, interval)) : maxBackoff;
        return Math.min(cap, Math.max(1, previous) * 2);
    }

    private long runChannels(Extractor e, ChannelFace face, long now, int maxSlots, int maxCalls, int maxBackoff) {
        int side = face.side.get3DDataValue();
        if (face.paused() || face.pulls() == 0) {
            e.stuckSince[side] = 0;
            return Long.MAX_VALUE;
        }
        ChannelSchedule schedule = e.schedule(side);
        int callsBefore = tickCalls;
        long next = transferChannels(e, face, schedule, now, maxSlots, maxCalls, maxBackoff);

        // Not after a send, for a pipe its own transfer removed, or while a leaking source is held (step P58).
        e.idleMask &= ~(1 << side);
        if (tickCalls != callsBefore && e.sideLastRun[side] != now && e.index >= 0 && e.sideHeldUntil[side] <= now
                && sleepWithoutSource(e, face, schedule)) {
            return Long.MAX_VALUE;
        }

        // One entry per physical side. Preserve a blocked result while that channel backs off,
        // even if an empty sibling retries sooner. A successful channel wins across resources.
        int summary = SideStatus.STARTING;
        for (int r = 0; r < PipeKind.RESOURCE_COUNT; r++) {
            if (!e.kind.carries(r)) continue;
            int result = SideStatus.STARTING;
            for (int bits = face.pulls(); bits != 0; bits &= bits - 1) {
                int i = Integer.numberOfTrailingZeros(bits);
                if (face.allows(i, r, false)) {
                    result = SideStatus.better(result, schedule.status[r * ChannelFace.LIMIT + i]);
                }
            }
            if (result == SideStatus.NO_MATCHING_INSERT) result = SideStatus.NO_DESTINATION;
            e.sideStatus[r * 6 + side] = (byte) result;
            summary = SideStatus.better(summary, result);
        }
        noteStuck(e, side, summary == SideStatus.WAITING || summary == SideStatus.NO_DESTINATION, now);
        return next;
    }

    private long transferChannels(Extractor e, ChannelFace face, ChannelSchedule schedule, long now,
                                  int maxSlots, int maxCalls, int maxBackoff) {
        Direction direction = face.side;
        int side = direction.get3DDataValue();
        int tier = e.speedTier(e.data,direction);
        long next = Long.MAX_VALUE;
        int start = schedule.firstResource;
        for (int offset=0; offset<PipeKind.RESOURCE_COUNT; offset++) {
            int r = (start + offset) % PipeKind.RESOURCE_COUNT;
            if (!e.kind.carries(r)) continue;
            int slot = r*6+side;
            int interval = UpgradeSpeeds.sendInterval(r,tier,0);
            long window = e.resourceLastRun[slot] + interval;
            if (now < window) {
                next = Math.min(next,window);
                continue;
            }
            int left = UpgradeSpeeds.amount(PipeKind.ofResource(r),tier);
            int first = schedule.cursor[r];
            boolean empty = false;
            int callsLeft = maxCalls;
            for (int n=0; n<ChannelFace.LIMIT && left>0; n++) {
                int i = (first+n) % ChannelFace.LIMIT;
                if (!face.allows(i,r,false)) continue;
                var rule = face.rule(i);
                int k = r*ChannelFace.LIMIT+i;
                // A signal change can stop a blocked channel before its next scheduled retry.
                RedstoneMode mode = rule.redstoneMode(direction);
                if (mode != RedstoneMode.PULSE && !schedule.permitted(e, mode, k, false)) {
                    schedule.status[k] = SideStatus.REDSTONE_OFF;
                    if (!e.poweredKnown) next = Math.min(next, now + SIGNAL_RETRY_TICKS);
                    continue;
                }
                // Apply the current interval to the last success, including changes made during a cooldown.
                int delay = resourceInterval(rule,direction,r,tier);
                long due = Math.max(schedule.lastSent[k]+delay,schedule.retry[k]);
                if (now < due) {
                    next = Math.min(next,due);
                    continue;
                }
                if (mode == RedstoneMode.PULSE && !schedule.pending[k]) {
                    schedule.status[k] = SideStatus.WAITING_FOR_PULSE;
                    if (!e.poweredKnown) next = Math.min(next, now + SIGNAL_RETRY_TICKS);
                    continue;
                }
                if (callsLeft <= 0) {
                    schedule.cursor[r] = i;
                    next = Math.min(next,now+1);
                    break;
                }
                if (outOfBudget || budgetSpent()) {
                    outOfBudget = true;
                    MoveBatch.flushGroup();
                    schedule.cursor[r] = i;
                    schedule.firstResource = r;
                    return now+1;
                }
                schedule.pending[k] = false;
                e.emptyItemScan = false;
                e.sawItems = false;
                e.calls = 0;
                e.select(i);
                e.remaining = left;
                e.itemScans[side] = schedule.scans[i];
                e.slotCursor[side] = schedule.slots[i];
                schedule.loadNotices(e, k, Extractor.statusBit(r, side));
                int moved;
                try {
                    moved = empty ? 0 : transfer(e,direction,r,tier,rule,maxSlots,callsLeft);
                    schedule.status[k] = e.destinations.isEmpty() ? (byte) SideStatus.NO_MATCHING_INSERT
                            : (byte) status(moved,false,e.sawItems);
                    empty |= r == PipeKind.ITEMS && e.emptyItemScan;
                } finally {
                    schedule.scans[i] = e.itemScans[side];
                    schedule.slots[i] = e.slotCursor[side];
                    schedule.saveNotices(e, k, Extractor.statusBit(r, side));
                    e.itemScans[side] = null;
                    e.remaining = Integer.MAX_VALUE;
                    e.select(0);
                }
                callsLeft -= Math.max(1,e.calls);
                tickCalls += Math.max(1,e.calls);
                // P58: the hold belongs to the physical source. Stop all its channels and resources at once.
                if (e.sideHeldUntil[side] > now) return e.sideHeldUntil[side];
                if (moved > 0) {
                    left -= moved;
                    schedule.lastSent[k] = now;
                    schedule.backoff[k] = 0;
                    schedule.cursor[r] = (i+1)%ChannelFace.LIMIT;
                    e.resourceLastRun[slot] = now;
                    e.sideLastRun[side] = now;
                    face.moved(now);
                    noteMoved(e,slot,moved,now);
                    next = Math.min(next,now+interval);
                } else {
                    int factor = retryFactor(schedule.backoff[k], delay, maxBackoff, e.sawItems,
                            r == PipeKind.ITEMS && e.sawItems);
                    schedule.backoff[k] = factor;
                    schedule.retry[k] = now+(long)delay*factor;
                    next = Math.min(next,schedule.retry[k]);
                }
                if (e.index < 0 || e.sortedFor == null || !e.sortedFor.valid) return now+1;
            }
        }
        return next;
    }

    /**
     * True (and the face sleeps) if a channel face that tried and moved nothing has no inventory, tank or battery next
     * to it: like an ordinary side it costs nothing until a neighbor or its capability changes
     * (Extractor.wakeIdleSides).
     */
    private boolean sleepWithoutSource(Extractor e, ChannelFace face, ChannelSchedule schedule) {
        Direction direction = face.side;
        int side = direction.get3DDataValue();
        if (outOfBudget || !Loaded.isLoaded(level, e.pos.relative(direction)) || e.hasAnySource(level, direction)) {
            return false;
        }
        schedule.wake(); // no channel's retry may hold up the restart; a send's cooldown (lastSent) still counts
        for (int r = 0; r < PipeKind.RESOURCE_COUNT; r++) {
            for (int i = 0; i < ChannelFace.LIMIT; i++) {
                if (face.allows(i, r, false)) {
                    schedule.status[r * ChannelFace.LIMIT + i] = SideStatus.NO_SOURCE;
                }
            }
        }
        e.setStatus(side, SideStatus.NO_SOURCE);
        e.stuckSince[side] = 0;
        e.idleMask |= 1 << side;
        return true;
    }

    /** Step 123: woken sides start at most this many ticks apart (see the offset in the side loop). */
    private static final int MAX_SPREAD_TICKS = 20;

    /**
     * Step 123: ticks between sends of one resource on a pull side: the upgrade's interval, or the side's Send every
     * when slower. Pulse mode sends once per pulse, so there only the upgrade counts.
     */
    static int resourceInterval(PipeDataBlockEntity data, Direction direction, int resource, int tier) {
        int setting = data.redstoneMode(direction) == RedstoneMode.PULSE ? 0 : data.sendInterval(direction, resource);
        return UpgradeSpeeds.sendInterval(resource, tier, setting);
    }

    /** Step 123: how often a pull side wakes: its resource's interval; a universal side wakes for its soonest one. */
    private static int sideInterval(Extractor extractor, PipeDataBlockEntity data, Direction direction, int tier) {
        if (extractor.kind != PipeKind.UNIVERSAL) {
            return resourceInterval(data, direction, extractor.kind.resource(), tier);
        }
        int soonest = Integer.MAX_VALUE;
        for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
            if (extractor.kind.carries(resource) && data.pullsResource(direction, resource)) {
                soonest = Math.min(soonest, resourceInterval(data, direction, resource, tier));
            }
        }
        return soonest == Integer.MAX_VALUE ? UpgradeSpeeds.interval(extractor.kind, tier) : soonest;
    }

    public static void remove(ServerLevel level) {
        MANAGERS.remove(level);
    }

    public static void clearAll() {
        MANAGERS.clear();
        PENDING_CHUNK_EVENTS.clear();
        EnergyTransfer.forgetRouteCaps();
        resetTicketCounters();
        PENDING_WATCH_EVENTS.clear();
    }

    /**
     * A chunk loaded or unloaded. Any network in it, or waiting at its edge, is dropped and
     * rebuilt the next time it is needed.
     */
    public static void onChunkEvent(ServerLevel level, long chunkPos) {
        if (level.getServer().isSameThread()) {
            NetworkManager manager = MANAGERS.get(level);
            if (manager != null) {
                manager.onChunkChanged(chunkPos);
            }
        } else {
            PENDING_CHUNK_EVENTS.add(new PendingChunkEvent(level, chunkPos));
        }
    }

    /** Called at the start of every server tick. Does nothing unless chunk events were queued. */
    public static void processPendingChunkEvents() {
        if (!PENDING_WATCH_EVENTS.isEmpty()) {
            processPendingWatchEvents();
        }
        if (PENDING_CHUNK_EVENTS.isEmpty()) {
            return;
        }
        PendingChunkEvent event;
        while ((event = PENDING_CHUNK_EVENTS.poll()) != null) {
            NetworkManager manager = MANAGERS.get(event.level());
            if (manager != null) {
                manager.onChunkChanged(event.chunkPos());
            }
        }
    }

    /**
     * Review R17 (2026-11-10): a chunk's ticket level changed.
     * <p>
     * A chunk a player walks away from first loses its ticket and only later leaves memory; if the player comes back
     * in between, it just gets the ticket back. The game sends no load or unload event for either step, but for the
     * pipes (see Loaded) the chunk did stop and start being loaded. Without this, a network rebuilt in between stayed
     * cut at that chunk, and pipes kept delivering into a chunk without a ticket, where the game no longer marks a
     * changed chest for saving (Level.blockEntityChanged), so what they delivered could be lost.
     * <p>
     * The game calls this for every level change of every chunk (thousands when a player moves), and reports a level
     * that goes up as "down to unloaded, then up to the new level": a chunk that never stopped being loaded looks as
     * if it left and came back. So this only compares two numbers and, for the few chunks that crossed the line, looks
     * the chunk up and notes it; settleTicketCrossings checks what is really there, later. Never reads the world.
     */
    public static void onTicketLevel(ServerLevel level, long chunkPos, int oldLevel, int newLevel) {
        ticketChanges++;
        if ((oldLevel <= LOADED_TICKET_LEVEL) == (newLevel <= LOADED_TICKET_LEVEL)) {
            return;
        }
        ticketLineCrossings++;
        // Step 162: redstone lines touching this chunk are looked at again at the end of the tick.
        RedstoneLines.onTicketCrossing(level, chunkPos);
        if (!level.getServer().isSameThread()) {
            PENDING_CHUNK_EVENTS.add(new PendingChunkEvent(level, chunkPos)); // not expected: the plain, safe way
            return;
        }
        NetworkManager manager = MANAGERS.get(level);
        if (manager != null && manager.networksByChunk.containsKey(chunkPos)) {
            manager.ticketCrossings.add(chunkPos);
            ticketChunksNoted++;
        }
    }

    /**
     * Review R17: looks at the chunks onTicketLevel noted. A network is dropped (and rebuilt when next needed) if it
     * has pipes in a chunk that isn't loaded any more, or waits at the edge of a chunk that is loaded now. A chunk
     * whose level only dipped and came back changes nothing. Runs before pipes move anything (tick, pushNetwork).
     */
    private void settleTicketCrossings() {
        LongIterator iterator = ticketCrossings.iterator();
        while (iterator.hasNext()) {
            long chunk = iterator.nextLong();
            ReferenceArrayList<PipeNetwork> here = networksByChunk.get(chunk);
            if (here == null) {
                continue;
            }
            boolean loaded = Loaded.chunk(level, ChunkPos.getX(chunk), ChunkPos.getZ(chunk)) != null;
            for (int i = 0; i < here.size(); i++) {
                PipeNetwork network = here.get(i);
                if (loaded ? network.missingChunks.contains(chunk) : network.chunks.contains(chunk)) {
                    ticketScratch.add(network);
                }
            }
            for (int i = 0; i < ticketScratch.size(); i++) {
                invalidate(ticketScratch.get(i)); // takes it out of "here" too, hence the separate list
            }
            ticketNetworksDropped += ticketScratch.size();
            ticketScratch.clear();
        }
        ticketCrossings.clear();
    }

    /** Review R17: {ticket changes seen, crossed the loaded line, of those in chunks with pipes, networks dropped}. */
    public static long[] ticketCounters() {
        return new long[] {ticketChanges, ticketLineCrossings, ticketChunksNoted, ticketNetworksDropped};
    }

    /** Review R17: starts a new count (called by /daisychain stats after showing it). */
    public static void resetTicketCounters() {
        ticketChanges = 0;
        ticketLineCrossings = 0;
        ticketChunksNoted = 0;
        ticketNetworksDropped = 0;
    }

    private void onChunkChanged(long chunkPos) {
        ReferenceArrayList<PipeNetwork> affected = networksByChunk.remove(chunkPos);
        if (affected == null) {
            return;
        }
        for (int i = 0; i < affected.size(); i++) {
            invalidate(affected.get(i));
        }
    }

    // ---------------------------------------------------------------- neighbor watches (step 111)

    /** True if the block entity at pos already has a live watch. */
    public boolean isWatched(BlockPos pos) {
        Long2ObjectOpenHashMap<NeighborWatch> inChunk = watchesByChunk.get(ChunkPos.pack(pos));
        NeighborWatch watch = inChunk == null ? null : inChunk.get(pos.asLong());
        return watch != null && !watch.removed;
    }

    /**
     * Starts listening to capability changes of the block entity at pos (next to one of our pipes). Server thread only,
     * and never from inside NeoForge's invalidation callbacks (only from a pipe's scheduled tick).
     */
    public void watch(BlockPos pos) {
        long chunk = ChunkPos.pack(pos);
        Long2ObjectOpenHashMap<NeighborWatch> inChunk = watchesByChunk.get(chunk);
        if (inChunk == null) {
            inChunk = new Long2ObjectOpenHashMap<>();
            watchesByChunk.put(chunk, inChunk);
        }
        NeighborWatch watch = inChunk.get(pos.asLong());
        if (watch != null && !watch.removed) {
            return;
        }
        watch = new NeighborWatch(this, level, pos.immutable());
        inChunk.put(pos.asLong(), watch);
        level.registerCapabilityListener(watch.pos, watch);
    }

    /** The watch has nothing left to do; NeoForge drops it because onInvalidate returns false. */
    void dropWatch(NeighborWatch watch) {
        watch.removed = true;
        long chunk = ChunkPos.pack(watch.pos);
        Long2ObjectOpenHashMap<NeighborWatch> inChunk = watchesByChunk.get(chunk);
        if (inChunk != null && inChunk.get(watch.pos.asLong()) == watch) {
            inChunk.remove(watch.pos.asLong());
            if (inChunk.isEmpty()) {
                watchesByChunk.remove(chunk);
            }
        }
    }

    /** Queues a chunk load or unload for the watches (handled at the start of the next server tick). */
    public static void onChunkEventForWatches(ServerLevel level, long chunkPos, boolean loaded) {
        PENDING_WATCH_EVENTS.add(new PendingWatchEvent(level, chunkPos, loaded));
    }

    private static void processPendingWatchEvents() {
        PendingWatchEvent event;
        while ((event = PENDING_WATCH_EVENTS.poll()) != null) {
            if (event.loaded()) {
                scanLoadedChunk(event.level(), event.chunkPos());
            } else {
                NetworkManager manager = MANAGERS.get(event.level());
                if (manager != null) {
                    manager.dropWatchesIn(event.chunkPos());
                }
            }
        }
    }

    private void dropWatchesIn(long chunkPos) {
        Long2ObjectOpenHashMap<NeighborWatch> inChunk = watchesByChunk.remove(chunkPos);
        if (inChunk != null) {
            for (NeighborWatch watch : inChunk.values()) {
                watch.removed = true;
            }
        }
    }

    /**
     * A chunk loaded: every pipe of ours touching a block entity in it (or touching one across its edge) re-checks its
     * arms next tick, which also starts the watches again. Only block entities are looked at, never every block.
     */
    private static void scanLoadedChunk(ServerLevel level, long chunkPos) {
        int chunkX = ChunkPos.getX(chunkPos);
        int chunkZ = ChunkPos.getZ(chunkPos);
        LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            return;
        }
        for (Map.Entry<BlockPos, BlockEntity> entry : chunk.getBlockEntities().entrySet()) {
            if (!(entry.getValue() instanceof PipeDataBlockEntity data)) {
                NeighborWatch.scheduleRechecks(level, entry.getKey());
            } else if (!data.coverStateMatches()) {
                // Step 127: a covered pipe saved before covers were in the block state; its tick sets it.
                level.scheduleTick(entry.getKey(), data.getBlockState().getBlock(), 1);
            }
        }
        // Block entities in the four chunks around it that sit on the shared edge: a pipe in this chunk may touch them.
        scanEdge(level, chunkX - 1, chunkZ, chunkX * 16 - 1, Integer.MIN_VALUE);
        scanEdge(level, chunkX + 1, chunkZ, chunkX * 16 + 16, Integer.MIN_VALUE);
        scanEdge(level, chunkX, chunkZ - 1, Integer.MIN_VALUE, chunkZ * 16 - 1);
        scanEdge(level, chunkX, chunkZ + 1, Integer.MIN_VALUE, chunkZ * 16 + 16);
    }

    /** Block entities of chunk (x, z) on the column edgeX or the row edgeZ (MIN_VALUE = any). */
    private static void scanEdge(ServerLevel level, int chunkX, int chunkZ, int edgeX, int edgeZ) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            return;
        }
        for (Map.Entry<BlockPos, BlockEntity> entry : chunk.getBlockEntities().entrySet()) {
            BlockPos pos = entry.getKey();
            if ((edgeX == Integer.MIN_VALUE || pos.getX() == edgeX) && (edgeZ == Integer.MIN_VALUE || pos.getZ() == edgeZ)
                    && !(entry.getValue() instanceof PipeDataBlockEntity)) {
                NeighborWatch.scheduleRechecks(level, pos);
            }
        }
    }

    /**
     * Review R5: once a second while any are waiting, insert sides that follow redstone but couldn't read their
     * signal when their network was built try again; one that opens wakes the network's pulling pipes. Called from
     * tick(), not from the chunk events: the world must not be read while a chunk is in the middle of loading.
     */
    private void retryUnknownRedstone() {
        for (int n = unknownRedstone.size() - 1; n >= 0; n--) {
            PipeNetwork network = unknownRedstone.get(n);
            boolean stillUnknown = false;
            boolean opened = false;
            if (network.valid) {
                for (int i = 0; i < network.redstoneEndpoints.size(); i++) {
                    PipeNetwork.Endpoint endpoint = network.redstoneEndpoints.get(i);
                    if (!endpoint.redstoneUnknown()) {
                        continue;
                    }
                    BlockPos pipePos = endpoint.pipePos();
                    if (signalReadable(pipePos)) {
                        endpoint.setPowered(level.hasNeighborSignal(pipePos));
                        opened |= !endpoint.redstoneBlocked();
                    } else {
                        stillUnknown = true;
                    }
                }
            }
            if (opened) {
                for (int i = 0; i < network.boundExtractors.size(); i++) {
                    network.boundExtractors.get(i).wake();
                }
            }
            if (!stillUnknown) {
                unknownRedstone.remove(n);
            }
        }
    }

    /**
     * Review R13: only the pipe's "has settings" flag changed (a settings screen was opened, or closed without a
     * change). Its arms and the network are the same, so nothing is rebuilt; a pulling pipe just reads its block state
     * again on its next run.
     */
    public void onPipeDataFlagChanged(BlockPos pos) {
        Extractor changed = extractorsByPos.get(pos.asLong());
        if (changed != null) {
            changed.cachedState = null;
        }
    }

    /** The chunk for build(), if it is really loaded (review R4). Remembers the last one. */
    @Nullable
    private LevelChunk chunkForBuild(int chunkX, int chunkZ) {
        LevelChunk chunk = buildChunk;
        if (chunk != null && chunkX == buildChunkX && chunkZ == buildChunkZ) {
            return chunk;
        }
        chunk = Loaded.chunk(level, chunkX, chunkZ);
        if (chunk != null) {
            buildChunk = chunk;
            buildChunkX = chunkX;
            buildChunkZ = chunkZ;
        }
        return chunk;
    }

    /**
     * Step 118 (review R12): pipes a player just placed while the place event could still cancel it; BasePipeBlock
     * changes their neighbors in onPlace once it has passed. Entries live only within one placement call (onPlace or,
     * if cancelled, onRemove takes them out), so this stays empty in normal running.
     */
    private final Long2ObjectOpenHashMap<Placement> pendingPlacements = new Long2ObjectOpenHashMap<>();

    public record Placement(@Nullable Player player) {}

    public void markPlacement(BlockPos pos, @Nullable Player player) {
        pendingPlacements.put(pos.asLong(), new Placement(player));
    }

    /** Consume the pending placement once, on acceptance or cancellation. */
    @Nullable
    public Placement takePlacement(BlockPos pos) {
        return pendingPlacements.remove(pos.asLong());
    }

    /**
     * Step 117 (review R13, second half): an insert side's settings changed on the pipe at pos (priority, on/off,
     * filter, filter mode, Max stock, or a paste). Its destinations in the cached network are updated in place instead
     * of rebuilding the whole network. Only a priority change makes the network's pulling pipes sort again (within the
     * re-sort budget, step 39). A changed insert redstone mode still rebuilds: it decides which lists the destination
     * is in. Not called per tick.
     */
    public void onInsertSettingsChanged(BlockPos pos) {
        PipeNetwork network = networkByPipe.get(pos.asLong());
        if (network == null || !network.valid) {
            return; // the next build reads the new settings
        }
        PipeDataBlockEntity pipeData = level.getBlockEntity(pos) instanceof PipeDataBlockEntity data ? data : null;
        if (pipeData != null && pipeData.hasChannels()) {
            onPipeChanged(pos);
            return;
        }
        boolean priorityChanged = false;
        boolean found = false;
        long key = pos.asLong();
        for (int k = network.insertFrom(key), end = network.insertTo(key); k < end; k++) {
            PipeNetwork.Endpoint endpoint = network.insertAt(k);
            Direction side = endpoint.side();
            RedstoneMode mode = pipeData != null ? pipeData.insertRedstoneMode(side) : RedstoneMode.ALWAYS;
            if (mode != endpoint.redstoneMode()) {
                onPipeChanged(pos);
                return;
            }
            int priority = pipeData != null ? pipeData.priority(side) : 0;
            priorityChanged |= priority != endpoint.priority();
            readInsertSettings(endpoint, pipeData);
            found = true;
        }
        if (!found) {
            return;
        }
        if (pasted != null) {
            pasted.put(network, priorityChanged | pasted.getBoolean(network)); // woken once, in endPaste
        } else {
            wakePulls(network, priorityChanged);
        }
    }

    /**
     * The Settings Copier is about to change many insert sides in one go. Every change wakes all pulling pipes of its
     * network, so until endPaste the networks are only written down, and then each is woken once.
     */
    public void beginPaste() {
        if (pasted == null) {
            pasted = new Reference2BooleanOpenHashMap<>();
        }
    }

    public void endPaste() {
        Reference2BooleanOpenHashMap<PipeNetwork> changed = pasted;
        pasted = null;
        if (changed == null) {
            return;
        }
        for (Reference2BooleanMap.Entry<PipeNetwork> entry : changed.reference2BooleanEntrySet()) {
            if (entry.getKey().valid) { // a dropped network woke its pulls already
                wakePulls(entry.getKey(), entry.getBooleanValue());
            }
        }
    }

    private static void wakePulls(PipeNetwork network, boolean priorityChanged) {
        for (int i = 0; i < network.boundExtractors.size(); i++) {
            Extractor extractor = network.boundExtractors.get(i);
            if (priorityChanged) {
                extractor.needsResort = true;
            }
            extractor.wake(); // a destination may accept more now; sides that waited on a full network try again
        }
    }

    /** Copies an insert side's settings into its destination; no settings stored means the defaults. */
    private static void readInsertSettings(PipeNetwork.Endpoint endpoint, @Nullable PipeDataBlockEntity pipeData) {
        Direction side = endpoint.side();
        endpoint.setInsertSettings(pipeData != null ? pipeData.priority(side) : 0);
        for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
            if (pipeData == null) {
                endpoint.setInsertSettings(resource, false, null, false, 0);
            } else if (pipeData.carries(resource)) {
                endpoint.setInsertSettings(resource, !pipeData.acceptsResource(side, resource)
                        || (endpoint.face != null && !endpoint.face.allows(endpoint.channel,resource,true)),
                        pipeData.insertFilter(side, resource), pipeData.insertFilterDenies(side, resource),
                        pipeData.maxStock(side, resource));
            }
        }
    }

    /** Called when a pipe is placed, removed, or changes its arms. */
    public void onPipeChanged(BlockPos pos) {
        long packed = pos.asLong();
        Extractor changed = extractorsByPos.get(packed);
        if (changed != null) {
            changed.cachedState = null; // its arms changed: read the block state again on its next run
        }
        invalidateAt(packed);
        for (Direction direction : DIRECTIONS) {
            invalidateAt(BlockPos.offset(packed, direction));
        }
    }

    public boolean isCached(BlockPos pos) {
        PipeNetwork network = networkByPipe.get(pos.asLong());
        return network != null && network.valid;
    }

    /** Returns the network containing the pipe at pos, building it if needed. Null if there is no loaded pipe there. */
    @Nullable
    public PipeNetwork getOrBuild(BlockPos pos) {
        PipeNetwork network = networkByPipe.get(pos.asLong());
        if (network != null && network.valid) {
            return network;
        }
        BlockState state = Loaded.stateIfLoaded(level, pos); // review R4
        if (state == null || !BasePipeBlock.isResourcePipe(state)) { // step 161: redstone pipes are no item network
            return null;
        }
        return build(pos, state.getBlock());
    }

    public int networkCount() {
        return networks.size();
    }

    public int trackedPipeCount() {
        return networkByPipe.size();
    }

    public int trackedChunkCount() {
        return networksByChunk.size();
    }

    private void invalidateAt(long packedPos) {
        PipeNetwork network = networkByPipe.get(packedPos);
        if (network != null) {
            invalidate(network);
        }
    }

    private void invalidate(PipeNetwork network) {
        if (!network.valid) {
            return;
        }
        network.valid = false;
        releaseCaps(network); // step 119
        if (!unknownRedstone.isEmpty()) {
            unknownRedstone.remove(network);
        }
        LongArrayList pipes = network.pipes;
        for (int i = 0; i < pipes.size(); i++) {
            long pipe = pipes.getLong(i);
            if (networkByPipe.get(pipe) == network) {
                networkByPipe.remove(pipe);
            }
        }
        networks.remove(network);
        for (int i = 0; i < network.boundExtractors.size(); i++) {
            network.boundExtractors.get(i).wake();
        }
        network.boundExtractors.clear();
        removeFromChunkIndex(network, network.chunks);
        removeFromChunkIndex(network, network.missingChunks);
    }

    private void addToChunkIndex(PipeNetwork network, LongOpenHashSet chunkSet) {
        LongIterator iterator = chunkSet.iterator();
        while (iterator.hasNext()) {
            long chunk = iterator.nextLong();
            ReferenceArrayList<PipeNetwork> list = networksByChunk.get(chunk);
            if (list == null) {
                list = new ReferenceArrayList<>(2);
                networksByChunk.put(chunk, list);
            }
            list.add(network);
        }
    }

    private void removeFromChunkIndex(PipeNetwork network, LongOpenHashSet chunkSet) {
        LongIterator iterator = chunkSet.iterator();
        while (iterator.hasNext()) {
            long chunk = iterator.nextLong();
            ReferenceArrayList<PipeNetwork> list = networksByChunk.get(chunk);
            if (list != null) {
                list.remove(network);
                if (list.isEmpty()) {
                    networksByChunk.remove(chunk);
                }
            }
        }
    }

    /** Flood-fill from start over connected pipes of the same block. Stops at unloaded chunks. */
    private PipeNetwork build(BlockPos start, Block pipeBlock) {
        long startTime = System.nanoTime();
        PipeNetwork network = new PipeNetwork(pipeBlock);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        // The connected pipe's index for each pipe and direction (PipeNetwork.neighbors), filled along the way so path
        // distances never need to read the world again.
        IntArrayList graph = new IntArrayList();
        // Step 84: energy pipe tiers by pipe index, for route speeds (other pipe types have no tiers).
        boolean energy = pipeBlock instanceof EnergyPipeBlock;
        ByteArrayList pipeTiers = new ByteArrayList();
        Long2IntOpenHashMap indexByPipe = network.indexByPipe; // kept in the network (step 39)

        long startPacked = start.asLong();
        indexByPipe.put(startPacked, 0);
        network.pipes.add(startPacked);

        boolean unknownSignal = false;
        buildChunk = null;
        // The pipe list is the queue too: a pipe joins it, and gets its index, when a neighbor first links to it.
        for (int pipeIndex = 0; pipeIndex < network.pipes.size(); pipeIndex++) {
            long pipe = network.pipes.getLong(pipeIndex);
            for (int d = 0; d < 6; d++) {
                graph.add(-1);
            }
            if (energy) {
                pipeTiers.add((byte) 0); // set below; one per pipe, whatever happens
            }
            // Review R4: block states are read straight from chunks that are really loaded, never through the level
            // (which waits for a chunk that is still loading, and can keep one loaded that is on its way out).
            int pipeChunkX = SectionPos.blockToSectionCoord(BlockPos.getX(pipe));
            int pipeChunkZ = SectionPos.blockToSectionCoord(BlockPos.getZ(pipe));
            LevelChunk pipeChunk = chunkForBuild(pipeChunkX, pipeChunkZ);
            if (pipeChunk == null) {
                // Pipes only get here through a loaded check, so this shouldn't happen; if it does, wait for the chunk.
                network.missingChunks.add(ChunkPos.pack(pipeChunkX, pipeChunkZ));
                continue;
            }
            BlockState state = pipeChunk.getBlockState(cursor.set(pipe));
            if (!BasePipeBlock.sameNetwork(pipeBlock, state.getBlock())) {
                continue;
            }
            if (energy) {
                pipeTiers.set(pipeIndex, (byte) EnergyPipeBlock.tierOf(state.getBlock()));
            }
            network.chunks.add(ChunkPos.pack(
                    SectionPos.blockToSectionCoord(BlockPos.getX(pipe)),
                    SectionPos.blockToSectionCoord(BlockPos.getZ(pipe))));
            PipeNetwork previous = networkByPipe.put(pipe, network);
            if (previous != null && previous != network) {
                // Should not happen, but never let two live networks share a pipe.
                invalidate(previous);
                networkByPipe.put(pipe, network);
            }

            for (Direction direction : DIRECTIONS) {
                SideState side = state.getValue(BasePipeBlock.propertyFor(direction));
                if (side == SideState.NONE) {
                    continue;
                }
                long neighbor = BlockPos.offset(pipe, direction);
                int chunkX = SectionPos.blockToSectionCoord(BlockPos.getX(neighbor));
                int chunkZ = SectionPos.blockToSectionCoord(BlockPos.getZ(neighbor));
                LevelChunk neighborChunk = chunkForBuild(chunkX, chunkZ);
                if (neighborChunk == null) {
                    // Not loaded, or (review R4) still loading: the network stops here until that chunk's load event.
                    network.missingChunks.add(ChunkPos.pack(chunkX, chunkZ));
                    continue;
                }
                BlockState neighborState = neighborChunk.getBlockState(cursor.set(neighbor));
                if (BasePipeBlock.sameNetwork(pipeBlock, neighborState.getBlock())) {
                    int added = network.pipes.size();
                    int known = indexByPipe.putIfAbsent(neighbor, added);
                    if (known < 0) {
                        network.pipes.add(neighbor);
                    }
                    graph.set(pipeIndex * 6 + direction.get3DDataValue(), known < 0 ? added : known);
                } else {
                    PipeDataBlockEntity root = state.getValue(BasePipeBlock.HAS_DATA)
                            && level.getBlockEntity(cursor.set(pipe)) instanceof PipeDataBlockEntity be ? be : null;
                    ChannelFace face = root == null ? null : root.channels(direction);
                    boolean pull = side == SideState.EXTRACT;
                    int physical = network.endpoints.size();
                    // One physical pull marker and a destination for each enabled insert number.
                    for (int number = pull ? -1 : 0; number < (face == null ? (pull ? 0 : 1) : ChannelFace.LIMIT); number++) {
                        if (number >= 0 && face != null && !face.runs(number,true)) continue;
                        var endpoint = new PipeNetwork.Endpoint(BlockPos.of(pipe),pipeIndex,direction,number < 0);
                        endpoint.channel = Math.max(0,number);
                        endpoint.face = face;
                        endpoint.physicalIndex = physical;
                        if (number >= 0 && root != null) {
                            var pipeData = face == null ? root : face.rule(number);
                            readInsertSettings(endpoint,pipeData);
                            RedstoneMode insertRedstone = pipeData.insertRedstoneMode(direction);
                            if (insertRedstone != RedstoneMode.ALWAYS) {
                                // Step 40: follows the pipe's signal; unknown (area not loaded) counts as no signal.
                                BlockPos pipePos = endpoint.pipePos();
                                if (signalReadable(pipePos)) {
                                    endpoint.setRedstone(insertRedstone, level.hasNeighborSignal(pipePos));
                                } else {
                                    // Review R5: can't read the signal yet. Closed until it can be read, not guessed.
                                    endpoint.setRedstoneUnknown(insertRedstone);
                                    unknownSignal = true;
                                }
                                network.redstoneEndpoints.add(endpoint);
                            }
                        }
                        endpoint.index = network.endpoints.size();
                        if (number >= 0) {
                            claimCaps(endpoint); // step 119: reuse the target's caches from before the rebuild
                        }
                        network.endpoints.add(endpoint);
                    }
                }
            }
        }
        network.neighbors = graph.toIntArray();
        if (energy) {
            network.setPipeTiers(pipeTiers.toByteArray());
        }
        network.indexInsertEndpoints();

        network.buildNanos = System.nanoTime() - startTime;
        peakBuilds++;
        if (network.buildNanos > peakBuildNanos) {
            peakBuildNanos = network.buildNanos;
        }
        networks.add(network);
        addToChunkIndex(network, network.chunks);
        addToChunkIndex(network, network.missingChunks);
        buildChunk = null; // never hold on to a chunk between builds
        if (unknownSignal) {
            unknownRedstone.add(network);
        }
        return network;
    }

    private record PendingWatchEvent(ServerLevel level, long chunkPos, boolean loaded) {
    }

    private record PendingChunkEvent(ServerLevel level, long chunkPos) {
    }
}
