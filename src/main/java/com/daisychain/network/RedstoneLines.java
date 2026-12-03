package com.daisychain.network;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.RedstonePipeBlock;
import com.daisychain.block.SideState;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Step 162: the redstone pipes of one dimension, as lines (pipes joined by connected arms). A line is on when any of
 * its input (pull) sides reads a signal; then every pipe in it is POWERED and gives full power out of its output
 * (insert) sides. Nothing runs every tick on its own: pipes are marked "dirty" when something may have changed (a
 * neighbor of an input side, a pipe placed / broken / rewired, a chunk loaded or unloaded), and at the end of the tick
 * each dirty line is worked out once. A line's pipes and sides are cached until its shape changes; an input change
 * only re-reads its inputs. Neighbors are told only when the line's on/off really changed, so nothing recurses:
 * anything that marks a line dirty while lines are being worked out waits for the next tick.
 * <p>
 * Never loads chunks. A line only reaches the loaded part of the world. Step 183: a line that can't see all of itself
 * (it stops at an unloaded chunk, or an input can't be read because its block or that block's neighbors aren't loaded)
 * pauses like the rest of the mod: it turns on if a readable input is on, and otherwise keeps the state it has, instead
 * of switching off (which started "Off with signal" pipes and fired a pulse when the chunk came back). Pipes in unloaded
 * chunks keep their saved state until their chunk loads (it is checked again then). Server thread only.
 */
public final class RedstoneLines {
    private static final Map<ServerLevel, RedstoneLines> LINES = new IdentityHashMap<>();
    /** Chunk events that arrived off the server thread: (level, chunk, was a load). Handled at the next tick. */
    private static final Queue<ChunkEvent> PENDING = new ConcurrentLinkedQueue<>();
    private static final Direction[] DIRECTIONS = Direction.values();
    /** Neighbor updates for a strongly powered block: like a repeater, without updates and shape changes elsewhere. */
    private static final int SET_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
    /** Step 183: what a line's inputs say. UNKNOWN = none is on and at least one can't be read (or the line is cut). */
    private static final int OFF = 0;
    private static final int ON = 1;
    private static final int UNKNOWN = 2;

    private final ServerLevel level;
    private final Long2ObjectOpenHashMap<Line> lineByPipe = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<ReferenceArrayList<Line>> linesByChunk = new Long2ObjectOpenHashMap<>();
    private LongOpenHashSet dirty = new LongOpenHashSet();
    private LongOpenHashSet working = new LongOpenHashSet();
    private int stamp;

    private record ChunkEvent(ServerLevel level, long chunk, boolean load, int tries) {
    }

    /** A load event whose chunk isn't ready yet at the end of the tick is tried again for up to this many ticks. */
    private static final int LOAD_RETRIES = 40;
    /** Review R17 ticket crossings of chunks a line touches or stops at; settled at the end of the tick. */
    private final LongOpenHashSet ticketCrossings = new LongOpenHashSet();

    /** One line: its pipes, input sides and output sides (pipe pos + side), and the chunks it touches. */
    static final class Line {
        final long[] pipes;
        final long[] inputs;
        final byte[] inputSides;
        final long[] outputs;
        final byte[] outputSides;
        final long[] chunks;
        /** Step 183: the line stops at an unloaded chunk, so part of it (maybe an input) can't be seen. */
        final boolean cut;
        boolean valid = true;
        int stamp = -1;

        Line(long[] pipes, long[] inputs, byte[] inputSides, long[] outputs, byte[] outputSides, long[] chunks,
             boolean cut) {
            this.cut = cut;
            this.pipes = pipes;
            this.inputs = inputs;
            this.inputSides = inputSides;
            this.outputs = outputs;
            this.outputSides = outputSides;
            this.chunks = chunks;
        }
    }

    private RedstoneLines(ServerLevel level) {
        this.level = level;
    }

    public static RedstoneLines get(ServerLevel level) {
        return LINES.computeIfAbsent(level, RedstoneLines::new);
    }

    public static void remove(ServerLevel level) {
        LINES.remove(level);
        PENDING.removeIf(event -> event.level() == level); // step 168: a level that no longer ticks would keep them
    }

    public static void clearAll() {
        LINES.clear();
        PENDING.clear();
    }

    // ---------------------------------------------------------------- what marks lines dirty

    /** Something next to this pipe changed (it may read a different signal now). */
    public void markDirty(BlockPos pos) {
        dirty.add(pos.asLong());
    }

    /**
     * A redstone pipe was placed, broken or rewired at pos: the lines there and next to it are rebuilt (they may have
     * split or joined), and worked out at the end of the tick.
     */
    public void shapeChanged(BlockPos pos) {
        long packed = pos.asLong();
        invalidateAt(packed);
        dirty.add(packed);
        for (Direction direction : DIRECTIONS) {
            long next = BlockPos.offset(packed, direction);
            invalidateAt(next);
            dirty.add(next);
        }
    }

    /**
     * A chunk loaded or unloaded. Any thread. Handled at the end of the tick: a chunk that just loaded may not be
     * readable yet at the moment of the event.
     */
    public static void onChunkEvent(ServerLevel level, long chunk, boolean load) {
        PENDING.add(new ChunkEvent(level, chunk, load, 0));
    }

    /**
     * Review R17: a chunk crossed the loaded ticket line (a player walked away or came back) with no load / unload
     * event. This fires thousands of times as players move, so it only notes chunks a redstone line touches or stops
     * at (one lookup, no allocation); the end of the tick checks what is really loaded. Any thread (off the server
     * thread, which isn't expected, it takes the plain queue).
     */
    public static void onTicketCrossing(ServerLevel level, long chunk) {
        if (!level.getServer().isSameThread()) {
            PENDING.add(new ChunkEvent(level, chunk, true, 0));
            return;
        }
        RedstoneLines lines = LINES.get(level);
        if (lines != null && lines.linesByChunk.containsKey(chunk)) {
            lines.ticketCrossings.add(chunk);
        }
    }

    /** Returns false if a load couldn't be handled yet (the chunk isn't readable). */
    private boolean chunkChanged(long chunk, boolean load) {
        ReferenceArrayList<Line> lines = linesByChunk.remove(chunk);
        if (lines != null) {
            for (Line line : lines.toArray(new Line[0])) {
                invalidate(line); // its pipes in loaded chunks are worked out again (a line stopping here grows into it)
            }
        }
        return !load || scanChunk(chunk);
    }

    /**
     * A chunk just loaded: its redstone pipes kept the state they were saved with, which may be stale (an input in
     * another chunk changed meanwhile). Marks them dirty. Only sections whose palette holds a redstone pipe are looked
     * through, so a chunk without one costs a few palette checks.
     */
    private boolean scanChunk(long chunk) {
        int chunkX = ChunkPos.getX(chunk);
        int chunkZ = ChunkPos.getZ(chunk);
        LevelChunk levelChunk = Loaded.chunk(level, chunkX, chunkZ);
        if (levelChunk == null) {
            return false; // not readable (yet)
        }
        LevelChunkSection[] sections = levelChunk.getSections();
        for (int s = 0; s < sections.length; s++) {
            LevelChunkSection section = sections[s];
            if (section == null || section.hasOnlyAir()
                    || !section.getStates().maybeHas(state -> state.getBlock() instanceof RedstonePipeBlock)) {
                continue;
            }
            int baseY = levelChunk.getSectionYFromSectionIndex(s) << 4;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        if (section.getBlockState(x, y, z).getBlock() instanceof RedstonePipeBlock) {
                            dirty.add(BlockPos.asLong((chunkX << 4) + x, baseY + y, (chunkZ << 4) + z));
                        }
                    }
                }
            }
        }
        return true;
    }

    private void invalidateAt(long packed) {
        Line line = lineByPipe.get(packed);
        if (line != null) {
            invalidate(line);
        }
    }

    private void invalidate(Line line) {
        if (!line.valid) {
            return;
        }
        line.valid = false;
        for (long pipe : line.pipes) {
            if (lineByPipe.get(pipe) == line) {
                lineByPipe.remove(pipe);
            }
            dirty.add(pipe);
        }
        for (long chunk : line.chunks) {
            ReferenceArrayList<Line> inChunk = linesByChunk.get(chunk);
            if (inChunk != null) {
                inChunk.remove(line);
                if (inChunk.isEmpty()) {
                    linesByChunk.remove(chunk);
                }
            }
        }
    }

    // ---------------------------------------------------------------- the tick

    /** End of every server tick, for every level. Does nothing unless something was marked. */
    public static void tickAll(ServerLevel level) {
        if (!PENDING.isEmpty()) {
            // Only this level's events: each level ticks once per server tick, so a load waiting for its chunk is
            // tried once per tick (step 168; before, every level's tick used up the same retries).
            java.util.ArrayList<ChunkEvent> keep = null;
            for (int i = PENDING.size(); i > 0; i--) {
                ChunkEvent event = PENDING.poll();
                if (event == null) {
                    break;
                }
                ChunkEvent next = event.level() != level ? event
                        : !get(level).chunkChanged(event.chunk(), event.load()) && event.tries() < LOAD_RETRIES
                                ? new ChunkEvent(level, event.chunk(), true, event.tries() + 1) : null;
                if (next != null) {
                    if (keep == null) {
                        keep = new java.util.ArrayList<>();
                    }
                    keep.add(next);
                }
            }
            if (keep != null) {
                PENDING.addAll(keep);
            }
        }
        RedstoneLines lines = LINES.get(level);
        if (lines != null && !lines.ticketCrossings.isEmpty()) {
            // Settle: a chunk that is really gone drops its part of the lines; one that is (still / again) loaded is
            // looked at again (a crossing down and straight back up costs one rebuild of the lines there).
            long[] chunks = lines.ticketCrossings.toLongArray();
            lines.ticketCrossings.clear();
            for (long chunk : chunks) {
                lines.chunkChanged(chunk, Loaded.chunk(level, ChunkPos.getX(chunk), ChunkPos.getZ(chunk)) != null);
            }
        }
        if (lines != null && !lines.dirty.isEmpty()) {
            lines.tick();
        }
    }

    private void tick() {
        // Swap: anything marked while these lines are worked out (our own neighbor updates) waits for the next tick.
        LongOpenHashSet todo = dirty;
        dirty = working;
        working = todo;
        stamp++;
        var iterator = todo.iterator();
        while (iterator.hasNext()) {
            long packed = iterator.nextLong();
            Line line = lineByPipe.get(packed);
            if (line == null || !line.valid) {
                BlockState state = Loaded.stateIfLoaded(level, BlockPos.of(packed));
                if (state == null || !(state.getBlock() instanceof RedstonePipeBlock)) {
                    continue;
                }
                line = build(packed);
            }
            if (line.stamp != stamp) {
                line.stamp = stamp;
                int signal = readInputs(line);
                if (signal != UNKNOWN) { // step 183: can't tell: keep what it is, like a paused network
                    apply(line, signal == ON);
                }
            }
        }
        todo.clear();
    }

    /**
     * ON if any input side of the line reads a signal; else UNKNOWN if an input can't be read or the line is cut by an
     * unloaded chunk (step 183); else OFF.
     */
    private int readInputs(Line line) {
        boolean unknown = line.cut;
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int i = 0; i < line.inputs.length; i++) {
            Direction side = DIRECTIONS[line.inputSides[i]];
            at.set(line.inputs[i]).move(side);
            if (level.isOutsideBuildHeight(at)) {
                continue; // nothing there: no signal
            }
            if (!signalReadable(at)) {
                unknown = true;
                continue;
            }
            if (level.getSignal(at, side) > 0) {
                return ON;
            }
        }
        return unknown ? UNKNOWN : OFF;
    }

    /**
     * Step 183: true if the block at pos and its neighbors are in really loaded chunks. Reading a signal from a solid
     * block asks that block's neighbors too, so checking pos alone could load a chunk next to it.
     */
    private boolean signalReadable(BlockPos pos) {
        int minX = SectionPos.blockToSectionCoord(pos.getX() - 1);
        int maxX = SectionPos.blockToSectionCoord(pos.getX() + 1);
        int minZ = SectionPos.blockToSectionCoord(pos.getZ() - 1);
        int maxZ = SectionPos.blockToSectionCoord(pos.getZ() + 1);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (Loaded.chunk(level, x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Sets every loaded pipe of the line to on / off; then tells the blocks on the changed pipes' output sides. */
    private void apply(Line line, boolean on) {
        LongArrayList changed = null;
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (long pipe : line.pipes) {
            at.set(pipe);
            BlockState state = Loaded.stateIfLoaded(level, at);
            if (state == null || !(state.getBlock() instanceof RedstonePipeBlock)
                    || state.getValue(RedstonePipeBlock.POWERED) == on) {
                continue;
            }
            level.setBlock(at, state.setValue(RedstonePipeBlock.POWERED, on), SET_FLAGS);
            if (changed == null) {
                changed = new LongArrayList();
            }
            changed.add(pipe);
        }
        if (changed == null) {
            return;
        }
        LongOpenHashSet changedSet = new LongOpenHashSet(changed);
        for (int i = 0; i < line.outputs.length; i++) {
            if (changedSet.contains(line.outputs[i])) {
                notifyOutput(BlockPos.of(line.outputs[i]), DIRECTIONS[line.outputSides[i]]);
            }
        }
    }

    /**
     * The pipe at pipePos changed what it gives out of side: tell the block there, and (as for a repeater, since the
     * pipe powers it strongly) that block's other neighbors. Only loaded positions.
     */
    public static void notifyOutput(ServerLevel level, BlockPos pipePos, Direction side, Block pipeBlock) {
        BlockPos target = pipePos.relative(side);
        if (!Loaded.isLoaded(level, target)) {
            return;
        }
        level.neighborChanged(target, pipeBlock, null); // 26.1: no source position, an orientation (none)
        BlockPos.MutableBlockPos next = new BlockPos.MutableBlockPos();
        for (Direction direction : DIRECTIONS) {
            if (direction == side.getOpposite()) {
                continue; // the pipe itself
            }
            next.setWithOffset(target, direction);
            if (Loaded.isLoaded(level, next)) {
                level.neighborChanged(next, pipeBlock, null);
            }
        }
    }

    private void notifyOutput(BlockPos pipePos, Direction side) {
        BlockState state = level.getBlockState(pipePos);
        notifyOutput(level, pipePos, side, state.getBlock());
    }

    // ---------------------------------------------------------------- building a line

    /** Flood fill from a redstone pipe through connected arms to other redstone pipes, loaded chunks only. */
    private Line build(long start) {
        LongOpenHashSet seen = new LongOpenHashSet();
        LongArrayFIFOQueue queue = new LongArrayFIFOQueue();
        LongArrayList pipes = new LongArrayList();
        LongArrayList inputs = new LongArrayList();
        LongArrayList outputs = new LongArrayList();
        it.unimi.dsi.fastutil.bytes.ByteArrayList inputSides = new it.unimi.dsi.fastutil.bytes.ByteArrayList();
        it.unimi.dsi.fastutil.bytes.ByteArrayList outputSides = new it.unimi.dsi.fastutil.bytes.ByteArrayList();
        LongOpenHashSet chunks = new LongOpenHashSet();
        boolean cut = false;
        seen.add(start);
        queue.enqueue(start);
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos next = new BlockPos.MutableBlockPos();
        while (!queue.isEmpty()) {
            long packed = queue.dequeueLong();
            at.set(packed);
            BlockState state = Loaded.stateIfLoaded(level, at);
            if (state == null || !(state.getBlock() instanceof RedstonePipeBlock)) {
                continue;
            }
            pipes.add(packed);
            chunks.add(ChunkPos.pack(at));
            for (Direction direction : DIRECTIONS) {
                SideState side = state.getValue(BasePipeBlock.propertyFor(direction));
                if (side == SideState.EXTRACT) {
                    inputs.add(packed);
                    inputSides.add((byte) direction.get3DDataValue());
                    // Step 183: the chunks the input's signal is read from (its block and that block's neighbors), so
                    // the line is worked out again when one of them loads, unloads or loses its ticket.
                    next.setWithOffset(at, direction);
                    for (int x = SectionPos.blockToSectionCoord(next.getX() - 1);
                         x <= SectionPos.blockToSectionCoord(next.getX() + 1); x++) {
                        for (int z = SectionPos.blockToSectionCoord(next.getZ() - 1);
                             z <= SectionPos.blockToSectionCoord(next.getZ() + 1); z++) {
                            chunks.add(ChunkPos.pack(x, z));
                        }
                    }
                    continue;
                }
                if (side != SideState.CONNECTED) {
                    continue;
                }
                next.setWithOffset(at, direction);
                BlockState neighbor = Loaded.stateIfLoaded(level, next);
                if (neighbor == null) {
                    // Unloaded: the line stops here. It is listed under that chunk too, so it is built again (and
                    // grows into it) when the chunk loads or gets its ticket back.
                    chunks.add(ChunkPos.pack(next));
                    cut = true;
                    continue;
                }
                if (neighbor.getBlock() instanceof RedstonePipeBlock) {
                    if (neighbor.getValue(BasePipeBlock.propertyFor(direction.getOpposite())) == SideState.CONNECTED
                            && seen.add(next.asLong())) {
                        queue.enqueue(next.asLong());
                    }
                    continue;
                }
                outputs.add(packed);
                outputSides.add((byte) direction.get3DDataValue());
            }
        }
        Line line = new Line(pipes.toLongArray(), inputs.toLongArray(), inputSides.toByteArray(),
                outputs.toLongArray(), outputSides.toByteArray(), chunks.toLongArray(), cut);
        for (long pipe : line.pipes) {
            Line old = lineByPipe.put(pipe, line);
            if (old != null && old != line && old.valid) {
                // A cached line that this one reached (two parts joined, e.g. a chunk between them loaded).
                old.valid = false;
                for (long chunk : old.chunks) {
                    ReferenceArrayList<Line> inChunk = linesByChunk.get(chunk);
                    if (inChunk != null) {
                        inChunk.remove(old);
                        if (inChunk.isEmpty()) {
                            linesByChunk.remove(chunk); // step 183: don't keep empty lists for chunks no line uses
                        }
                    }
                }
            }
        }
        for (long chunk : line.chunks) {
            linesByChunk.computeIfAbsent(chunk, c -> new ReferenceArrayList<>()).add(line);
        }
        return line;
    }

    // ---------------------------------------------------------------- for /daisychain stats and tests

    public int lineCount() {
        int count = 0;
        for (Line line : new java.util.HashSet<>(lineByPipe.values())) {
            if (line.valid) {
                count++;
            }
        }
        return count;
    }
}
