package com.daisychain.network;

import javax.annotation.Nullable;

/** Identity keys, scoped to one resource pass. Source counts use a null handler. */
final class StockCounts {
    private static final int CAPACITY = 16;
    private final Object[] handlers = new Object[CAPACITY];
    private final Object[] resources = new Object[CAPACITY];
    private final long[] totals = new long[CAPACITY];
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

    void remember(@Nullable Object handler, Object resource, long total) {
        if (size < CAPACITY) {
            handlers[size] = handler;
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

    /** Tanks may report 64-bit amounts, even when the pipe only moves an int per transfer. */
    static long addAmount(long total, long amount) {
        return total + Math.min(Math.max(0L, amount), Long.MAX_VALUE - total);
    }

    void clear() {
        while (size > 0) {
            handlers[--size] = null;
            resources[size] = null;
        }
    }
}
