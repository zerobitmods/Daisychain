package com.daisychain.item;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

import javax.annotation.Nullable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Settings Copier state per player (step 48d), server thread only, never saved:
 * <ul>
 *   <li>the paste waiting for its confirming second click (a side, or a whole network when the center was clicked);</li>
 *   <li>the paste streak: after a confirmed side paste, more sides paste with one click until the player stops for
 *       {@link #STREAK_TICKS};</li>
 *   <li>the last {@link #HISTORY} paste batches (each one network paste, or one streak) with each side's settings from
 *       before, so each can be undone once (step 48e: was only the latest);</li>
 *   <li>the undone batches, newest first, so each can be redone (step 48h); a new paste clears them.</li>
 * </ul>
 * Cleared when the player logs out and when the server stops.
 */
public final class CopierSessions {

    /** How long a "click again to paste" request stays open: 3 seconds. */
    public static final long CONFIRM_TICKS = 60;
    /** How long a paste streak waits for the next side: 5 seconds. */
    public static final long STREAK_TICKS = 100;
    /** How many recent pastes can still be undone. */
    public static final int HISTORY = 5;
    /** Most settings one player's undo history holds, and as much again for redo. The newest paste is always kept. */
    private static final long MAX_BYTES = 64L * 1024 * 1024;

    private static final int PRUNE_AT = 64;
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    private CopierSessions() {
    }

    public static Session of(UUID player) {
        return SESSIONS.computeIfAbsent(player, id -> new Session());
    }

    /** Same as {@link #of(UUID)}, pruning stale offline/fake-player sessions when the map grows. */
    public static Session of(Player player) {
        if (SESSIONS.size() >= PRUNE_AT) {
            MinecraftServer server = player.level().getServer();
            if (server != null) {
                SESSIONS.keySet().removeIf(id -> server.getPlayerList().getPlayer(id) == null);
            }
        }
        return of(player.getUUID());
    }

    @Nullable
    public static Session existing(UUID player) {
        return SESSIONS.get(player);
    }

    public static void remove(UUID player) {
        SESSIONS.remove(player);
    }

    public static void clearAll() {
        SESSIONS.clear();
    }

    /**
     * One side as it was before a paste (settings and upgrade) and right after it (to notice later changes). parked: the
     * settings the side had stored for its other direction, if the paste replaced those too (a copy with channels does).
     */
    public record SideChange(BlockPos pos, Direction side, boolean insert, CompoundTag before, int beforeUpgrade,
                             CompoundTag after, @Nullable CompoundTag parked) {
    }

    /** The sides changed by one network paste or one streak of side pastes. */
    public static final class Batch {
        public final int id;
        public final ResourceKey<Level> dimension;
        public final String pipe;
        public final List<SideChange> changes = new ArrayList<>();
        /** Size of the settings held here, without the shared ones. */
        private long bytes;

        public Batch(int id, ResourceKey<Level> dimension, String pipe) {
            this.id = id;
            this.dimension = dimension;
            this.pipe = pipe;
        }

        /**
         * Adds a changed side. One paste leaves the same settings on every side, and pasting on one side again finds
         * what the last paste left there, so a copy equal to one of the last change's is shared with it (the tags are
         * only ever read). Otherwise a big copy pasted on a thousand sides would be remembered a thousand times.
         */
        public void add(SideChange change) {
            SideChange last = changes.isEmpty() ? null : changes.get(changes.size() - 1);
            changes.add(new SideChange(change.pos(), change.side(), change.insert(), shared(last, change.before()),
                    change.beforeUpgrade(), shared(last, change.after()), shared(last, change.parked())));
        }

        /** The last change's copy of the same settings, or else this one, which then counts towards the size. */
        @Nullable
        private CompoundTag shared(@Nullable SideChange last, @Nullable CompoundTag tag) {
            if (tag == null) {
                return null;
            }
            if (last != null) {
                for (CompoundTag held : new CompoundTag[]{last.before(), last.after(), last.parked()}) {
                    if (tag.equals(held)) {
                        return held;
                    }
                }
            }
            bytes += tag.sizeInBytes();
            return tag;
        }
    }

    public static final class Session {
        private ResourceKey<Level> pendingDimension;
        private BlockPos pendingPos;
        @Nullable
        private Direction pendingSide; // null = the whole network
        private long pendingTime = Long.MIN_VALUE;

        private ResourceKey<Level> streakDimension;
        private long streakUntil = Long.MIN_VALUE;

        private int nextBatchId = 1;
        /** Newest first. */
        private final ArrayDeque<Batch> history = new ArrayDeque<>();
        /** Undone batches that can be redone, newest first. Only the sides the undo actually put back. */
        private final ArrayDeque<Batch> redo = new ArrayDeque<>();
        /** The batch a streak is adding to; null when the next change starts a new paste. */
        @Nullable
        private Batch open;

        /**
         * True if this is the second click on the same target within {@link #CONFIRM_TICKS}; that click uses up the
         * request. Otherwise this click becomes the first one (replacing any older request). side = null: network.
         */
        public boolean confirm(ResourceKey<Level> dimension, BlockPos pos, @Nullable Direction side, long now) {
            boolean match = pendingPos != null && pendingDimension == dimension && pendingPos.equals(pos)
                    && pendingSide == side && now >= pendingTime && now - pendingTime <= CONFIRM_TICKS;
            if (match) {
                pendingPos = null;
                return true;
            }
            pendingDimension = dimension;
            pendingPos = pos.immutable();
            pendingSide = side;
            pendingTime = now;
            return false;
        }

        public boolean inStreak(ResourceKey<Level> dimension, long now) {
            return streakDimension == dimension && now >= streakUntil - STREAK_TICKS && now <= streakUntil;
        }

        public void extendStreak(ResourceKey<Level> dimension, long now) {
            streakDimension = dimension;
            streakUntil = now + STREAK_TICKS;
        }

        /** New copied settings, a clear, or a network paste: requests and streaks start over. */
        public void reset() {
            pendingPos = null;
            streakUntil = Long.MIN_VALUE;
            open = null;
        }

        /** A new paste action begins: its first change starts a new batch (older batches stay undoable). */
        public void newAction() {
            open = null;
            wholeNetwork = false;
        }

        /** The same for a paste on a whole network: one batch whatever its size, so one undo takes it all back. */
        public void newNetworkAction() {
            newAction();
            wholeNetwork = true;
        }

        private boolean wholeNetwork;

        /**
         * Adds a changed side to the open batch, or starts a new one. Keeps at most {@link #HISTORY} batches, about
         * maxSides remembered sides and {@link #MAX_BYTES} of settings in total (oldest batches go first; the newest is
         * always kept), so memory stays bounded.
         */
        public void record(SideChange change, ResourceKey<Level> dimension, String pipe, int maxSides) {
            if (open == null || open.dimension != dimension || !open.pipe.equals(pipe)
                    || open.changes.size() >= maxSides || !wholeNetwork && open.bytes >= MAX_BYTES / 8) {
                open = new Batch(nextBatchId++, dimension, pipe);
                history.addFirst(open);
            }
            open.add(change);
            redo.clear(); // a new paste: what was undone before can't be redone any more
            trim(history, maxSides);
        }

        /** Puts a redone batch back in the undo history as the newest paste. */
        public void pushHistory(Batch batch, int maxSides) {
            history.addFirst(batch);
            open = null;
            trim(history, maxSides);
        }

        /** Remembers an undone batch for redo (newest first, at most HISTORY). */
        public void pushRedo(Batch batch) {
            redo.addFirst(batch);
            trim(redo, Integer.MAX_VALUE);
        }

        /** The newest undone batch, or null. */
        @Nullable
        public Batch peekRedo() {
            return redo.peekFirst();
        }

        public void removeRedo(Batch batch) {
            redo.remove(batch);
        }

        private static void trim(ArrayDeque<Batch> batches, int maxSides) {
            long total = 0;
            long bytes = 0;
            int kept = 0;
            for (Iterator<Batch> it = batches.iterator(); it.hasNext(); ) {
                Batch batch = it.next();
                total += batch.changes.size();
                bytes += batch.bytes;
                kept++;
                if (kept > 1 && (kept > HISTORY || total > maxSides || bytes > MAX_BYTES)) {
                    it.remove();
                }
            }
        }

        /** The copier's clicks: game time from which they count again, the last tick with one, and how many it had. */
        private long nextClick = Long.MIN_VALUE, clickTick = Long.MIN_VALUE;
        private int clicks;

        /**
         * True if a click with the copier may run now: six per tick, where one on a whole network counts twice (a lag
         * spike delivers several at once). Each asks claims and copies settings, and a modified client could send
         * hundreds.
         */
        public boolean useClick(boolean network, long now) {
            if (now < nextClick) {
                return false;
            }
            if (now != clickTick) {
                clickTick = now;
                clicks = 0;
            }
            clicks += network ? 2 : 1;
            return clicks <= 6;
        }

        /** After work on many pipes: the copier's next click counts this many ticks from now. */
        public void rest(long now, long ticks) {
            nextClick = now + ticks;
        }

        /** Game time from which the undo and redo keys work again. */
        private long nextKey = Long.MIN_VALUE;

        /**
         * True if the undo (or redo) key may run now. One press counts per tick, and a big batch makes the next wait a
         * little (a tick per 64 sides, 5 seconds at most): each side is checked, copied and pasted again, and a modified
         * client could send both keys in turn as fast as it likes.
         */
        public boolean useKey(boolean redoKey, long now) {
            if (now < nextKey) {
                return false;
            }
            Batch batch = redoKey ? redo.peekFirst() : history.peekFirst();
            nextKey = now + 1 + (batch == null ? 0 : Math.min(batch.changes.size() / 64, STREAK_TICKS));
            return true;
        }

        /** The batch the current paste is adding to, or null. */
        @Nullable
        public Batch openBatch() {
            return open;
        }

        /** The batch with this id if it can still be undone; id 0 = the newest. */
        @Nullable
        public Batch find(int id) {
            if (id == 0) {
                return history.peekFirst();
            }
            for (Batch batch : history) {
                if (batch.id == id) {
                    return batch;
                }
            }
            return null;
        }

        /** Removes a batch for undoing. Undoing the open batch also ends its streak. */
        public void remove(Batch batch) {
            history.remove(batch);
            if (batch == open) {
                open = null;
                streakUntil = Long.MIN_VALUE;
            }
        }
    }
}
