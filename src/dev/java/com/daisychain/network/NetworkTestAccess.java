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
}
