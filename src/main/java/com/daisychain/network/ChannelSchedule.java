package com.daisychain.network;

import com.daisychain.block.ChannelFace;
import com.daisychain.block.PipeKind;
import com.daisychain.block.RedstoneMode;

import java.util.Arrays;

/** One per configured pulling face. Retry wakes never reset a successful transfer's cooldown. */
final class ChannelSchedule {
    private static final int SIZE = ChannelFace.LIMIT * PipeKind.RESOURCE_COUNT;
    final long[] retry = new long[SIZE], lastSent = new long[SIZE];
    final int[] backoff = new int[SIZE];
    final byte[] status = new byte[SIZE];
    final boolean[] pending = new boolean[SIZE];
    final int[] cursor = new int[PipeKind.RESOURCE_COUNT];
    final int[] turns = new int[SIZE];

    final ItemTransfer.Scan[] scans = new ItemTransfer.Scan[ChannelFace.LIMIT];
    final int[] slots = new int[ChannelFace.LIMIT];
    int firstResource;

    /**
     * What Extractor.keepPausedMask / fillPausedMask say for the side, one bit per channel and resource (as status).
     * The transfer only knows the side's own bits, so a channel's are put there for its turn and taken back after it.
     */
    int keepPaused, fillPaused;

    void loadNotices(Extractor e, int slot, int sideBit) {
        int bit = 1 << slot;
        e.keepPausedMask = (keepPaused & bit) != 0 ? e.keepPausedMask | sideBit : e.keepPausedMask & ~sideBit;
        e.fillPausedMask = (fillPaused & bit) != 0 ? e.fillPausedMask | sideBit : e.fillPausedMask & ~sideBit;
    }

    void saveNotices(Extractor e, int slot, int sideBit) {
        int bit = 1 << slot;
        keepPaused = (e.keepPausedMask & sideBit) != 0 ? keepPaused | bit : keepPaused & ~bit;
        fillPaused = (e.fillPausedMask & sideBit) != 0 ? fillPaused | bit : fillPaused & ~bit;
        // The side's own bits are channel 1's again: an ordinary side, which is channel 1, reads them.
        loadNotices(e, slot / ChannelFace.LIMIT * ChannelFace.LIMIT, sideBit);
    }

    /** The side's channels changed: a deleted one takes its notices along. present: one bit per channel left. */
    void keepNotices(int present) {
        int left = 0;
        for (int r = 0; r < PipeKind.RESOURCE_COUNT; r++) {
            left |= present << (r * ChannelFace.LIMIT);
        }
        keepPaused &= left;
        fillPaused &= left;
    }

    ChannelSchedule() {
        Arrays.fill(lastSent, Long.MIN_VALUE / 2);
    }

    void recordStatus(int slot, int value) {
        status[slot] = (byte) value;
    }

    void wake() {
        Arrays.fill(status,(byte) SideStatus.STARTING);
        Arrays.fill(retry,0);
        Arrays.fill(backoff,0);
        Arrays.fill(scans,null);
    }

    // Include channels still on cooldown. An empty sibling must not erase a blocked channel's age.
    int summary(int resource) {
        int best = SideStatus.STARTING;
        int start = resource * ChannelFace.LIMIT;
        for (int k = start; k < start + ChannelFace.LIMIT; k++) {
            if (status[k] == SideStatus.MOVING) return SideStatus.MOVING;
            if (status[k] != SideStatus.STARTING) best = SideStatus.better(best, status[k]);
        }
        return best == SideStatus.NO_MATCHING_INSERT ? SideStatus.NO_DESTINATION : best;
    }

    /**
     * The pipe's redstone signal changed (rising: it came on). Channels that follow it drop their longer waits and may
     * try again one interval after their last try, like an ordinary side, so a redstone clock still can't make them run
     * faster.
     */
    void signalChanged(ChannelFace face, boolean rising, int tier) {
        for (int i=0; i<ChannelFace.LIMIT; i++) {
            if (!face.runs(i,false)) continue;
            var rule = face.rule(i);
            RedstoneMode mode = rule.redstoneMode(face.side);
            if (mode == RedstoneMode.ALWAYS || mode == RedstoneMode.PULSE && !rising) continue;
            for (int r=0; r<PipeKind.RESOURCE_COUNT; r++) {
                if (!face.allows(i,r,false)) continue;
                int slot = r*ChannelFace.LIMIT+i;
                if (mode == RedstoneMode.PULSE) {
                    pending[slot] = true;
                    retry[slot] = 0; // A failed attempt must not swallow the next pulse.
                    backoff[slot] = 0;
                } else if (backoff[slot] > 1) {
                    // retry is the last try plus backoff intervals (runChannels).
                    retry[slot] -= (long) NetworkManager.resourceInterval(rule, face.side, r, tier)
                            * (backoff[slot] - 1);
                    backoff[slot] = 1;
                }
            }
        }
    }

    boolean permitted(Extractor e, RedstoneMode mode, int slot, boolean pushing) {
        return switch (mode) {
            case ALWAYS -> true;
            case ON_WITH_SIGNAL -> e.poweredKnown && e.lastPowered;
            case OFF_WITH_SIGNAL -> e.poweredKnown && !e.lastPowered;
            case PULSE -> !pushing && pending[slot];
        };
    }
}
