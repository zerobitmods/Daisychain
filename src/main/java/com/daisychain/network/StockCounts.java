package com.daisychain.network;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

import javax.annotation.Nullable;

/** Identity keys, scoped to one resource pass. Source counts use a null handler. */
final class StockCounts {
    private static final int CAPACITY = 16;
    private final Object[] handlers = new Object[CAPACITY];
    private final Object[] resources = new Object[CAPACITY];
    private final long[] totals = new long[CAPACITY];
    /** Where each counted destination stands (null for a source). */
    private final BlockPos[] places = new BlockPos[CAPACITY];
    private int size;

    int find(@Nullable Object handler, Object resource) {
        for (int i = 0; i < size; i++) {
            if (resources[i] == resource && handlers[i] == handler) {
                return i;
            }
        }
        return -1;
    }

    long total(int index) {
        return totals[index];
    }

    void remember(@Nullable Object handler, Object resource, long total, @Nullable BlockPos place) {
        if (size < CAPACITY) {
            handlers[size] = handler;
            places[size] = place;
            resources[size] = resource;
            totals[size++] = total;
        }
    }

    void adjust(@Nullable Object handler, Object resource, long delta) {
        int index = find(handler, resource);
        if (index >= 0) {
            totals[index] += delta;
        }
    }

    /**
     * Counts what really went into the destination at place. A block can show a different handler on each face, and a
     * double chest one per half, all with the same contents: what was counted through the others is old now, so it is
     * forgotten and counted again if it is asked for. (Two valves of one big multiblock tank look like two tanks here:
     * each keeps its own count during a transfer, so that one transfer can put in up to twice what there was room for.)
     */
    void added(ServerLevel level, Object handler, Object resource, long delta, BlockPos place) {
        for (int i = size - 1; i >= 0; i--) {
            if (resources[i] != resource) {
                continue;
            }
            if (handlers[i] == handler) {
                totals[i] += delta;
            } else if (places[i] != null && sameInventory(level, places[i], place)) {
                size--; // the last entry takes its place
                handlers[i] = handlers[size];
                resources[i] = resources[size];
                totals[i] = totals[size];
                places[i] = places[size];
                handlers[size] = null;
                resources[size] = null;
                places[size] = null;
            }
        }
    }

    /** The same block, or the two halves of one double chest. */
    private static boolean sameInventory(ServerLevel level, BlockPos a, BlockPos b) {
        if (a.equals(b)) {
            return true;
        }
        if (a.distManhattan(b) != 1) {
            return false;
        }
        BlockState state = level.getBlockState(a);
        return state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                && a.relative(ChestBlock.getConnectedDirection(state)).equals(b);
    }

    /** Tanks may report 64-bit amounts, even when the pipe only moves an int per transfer. */
    static long addAmount(long total, long amount) {
        return total + Math.min(Math.max(0L, amount), Long.MAX_VALUE - total);
    }

    void clear() {
        while (size > 0) {
            handlers[--size] = null;
            resources[size] = null;
            places[size] = null;
        }
    }
}
