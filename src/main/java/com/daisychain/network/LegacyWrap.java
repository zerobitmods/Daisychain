package com.daisychain.network;

import javax.annotation.Nullable;
import java.util.function.Function;

/**
 * 26.1 port, interim (step P2, until the transfer rewrite): the transfer code still works on 1.21.1's handler
 * interfaces, so each NeoForge 26.1 handler from a capability cache is shown through NeoForge's own legacy wrapper
 * (IItemHandler.of, IFluidHandler.of, IEnergyStorage.of). One wrapper per cached handler, made again only when the
 * cache hands out a different handler, so nothing is allocated per tick.
 */
final class LegacyWrap<R, W> {
    @Nullable
    private R raw;
    @Nullable
    private W wrapped;

    @Nullable
    W of(@Nullable R handler, Function<R, W> wrap) {
        if (handler == null) {
            return null;
        }
        if (handler != raw) {
            raw = handler;
            wrapped = wrap.apply(handler);
        }
        return wrapped;
    }
}
