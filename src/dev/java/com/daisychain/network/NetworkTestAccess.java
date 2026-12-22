package com.daisychain.network;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * Dev only: what the game tests need from inside the network package. It is in the same package, so the mod itself
 * needs no public methods that only tests call.
 */
public final class NetworkTestAccess {
    private NetworkTestAccess() {
    }

    /** True while caches for that face of that block are held (in use or waiting to be dropped). */
    public static boolean holdsTargetCaps(NetworkManager manager, BlockPos target, Direction face) {
        return manager.targetCaps[face.get3DDataValue()].containsKey(target.asLong());
    }

    /** True if the pipe at pos has registered pull sides. */
    public static boolean hasExtractor(NetworkManager manager, BlockPos pos) {
        return manager.extractorsByPos.containsKey(pos.asLong());
    }

    /** Whether that side sleeps because nothing was next to it. */
    public static boolean sleeps(NetworkManager manager, BlockPos pos, Direction side) {
        Extractor extractor = manager.extractorsByPos.get(pos.asLong());
        return extractor != null && (extractor.idleMask & 1 << side.get3DDataValue()) != 0;
    }

    /** Leaves a sleeping side as a turn cut short by the time limit does: awake, still remembering "nothing here". */
    public static void wakeWithMemory(NetworkManager manager, BlockPos pos, Direction side, long nextRun) {
        Extractor extractor = manager.extractorsByPos.get(pos.asLong());
        extractor.idleMask &= ~(1 << side.get3DDataValue());
        extractor.sideNextRun[side.get3DDataValue()] = nextRun;
        extractor.nextRun = 0;
    }
}
