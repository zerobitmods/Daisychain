package com.daisychain.network;

import com.daisychain.block.ChannelFace;
import com.daisychain.block.PipeKind;
import com.daisychain.block.RedstoneMode;

import java.util.Arrays;

/** One per configured pulling face. Retry wakes never reset a successful transfer's cooldown. */
final class ChannelSchedule {
    private static final int SIZE = ChannelFace.LIMIT * PipeKind.RESOURCE_COUNT;
    final long[] retry = new long[SIZE], ready = new long[SIZE];
    final int[] backoff = new int[SIZE];
    final byte[] status = new byte[SIZE];
    final boolean[] pending = new boolean[SIZE];
    final int[] cursor = new int[PipeKind.RESOURCE_COUNT];
    final ItemTransfer.Scan[] scans = new ItemTransfer.Scan[ChannelFace.LIMIT];
    final int[] slots = new int[ChannelFace.LIMIT];
    int firstResource;

    void wake() {
        Arrays.fill(status,(byte) SideStatus.STARTING);
        Arrays.fill(retry,0);
        Arrays.fill(backoff,0);
        Arrays.fill(scans,null);
    }

    void pulse(ChannelFace face) {
        for (int i=0; i<ChannelFace.LIMIT; i++) {
            if (!face.runs(i,false) || face.rule(i).redstoneMode(face.side) != RedstoneMode.PULSE) continue;
            for (int r=0; r<PipeKind.RESOURCE_COUNT; r++) {
                if (face.allows(i,r,false)) pending[r*ChannelFace.LIMIT+i] = true;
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
