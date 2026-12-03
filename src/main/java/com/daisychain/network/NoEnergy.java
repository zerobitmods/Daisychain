package com.daisychain.network;

import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

/**
 * Step 141: the energy storage an energy or universal pipe shows on every side that isn't a pull side. It takes
 * nothing and gives nothing; it is there so blocks that only stay put on an energy block (Powah's Energizing Rod checks
 * its base face) can sit on a pipe. The pipe then feeds that block through its normal insert side. One shared
 * instance, so other mods asking or pushing into it cost no work and no allocation.
 */
public final class NoEnergy implements EnergyHandler {
    public static final NoEnergy INSTANCE = new NoEnergy();

    private NoEnergy() {
    }

    // 26.1 port: a NeoForge 26.1 EnergyHandler (step P9: the 1.21.1 IEnergyStorage view is gone).
    @Override
    public long getAmountAsLong() {
        return 0;
    }

    @Override
    public long getCapacityAsLong() {
        return 0;
    }

    @Override
    public int insert(int amount, TransactionContext transaction) {
        return 0;
    }

    @Override
    public int extract(int amount, TransactionContext transaction) {
        return 0;
    }
}
